# Suíte contratual silenciosa do gate, do hook e das fronteiras de estado.
param([switch]$Quiet)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$harness = Join-Path $root "scripts\validate-agent-harness.ps1"
$scriptHost = (Get-Command pwsh.exe -ErrorAction SilentlyContinue).Source
if (-not $scriptHost) { $scriptHost = (Get-Command powershell.exe -ErrorAction Stop).Source }

function Invoke-Gate {
    param([string[]]$Arguments)
    $output = (& $scriptHost -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $harness @Arguments 2>&1 | Out-String).Trim()
    [pscustomobject]@{ ExitCode = [int]$LASTEXITCODE; Output = $output }
}

$quietSuccess = Invoke-Gate @("-Quiet")
if ($quietSuccess.ExitCode -ne 0 -or $quietSuccess.Output) { throw "sucesso quiet produziu saída ou exit code inválido" }

$jsonSuccess = Invoke-Gate @("-Quiet", "-Json")
if ($jsonSuccess.ExitCode -ne 0) { throw "sucesso JSON falhou" }
$jsonSuccessResult = $jsonSuccess.Output | ConvertFrom-Json
if ($jsonSuccessResult.status -ne "pass" -or $jsonSuccessResult.exitCode -ne 0) { throw "envelope JSON de sucesso inválido" }

$stagedTests = Join-Path $root "scripts\tests\staged-snapshot.tests.ps1"
$stagedOutput = (& $scriptHost -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $stagedTests -Quiet 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $stagedOutput) { throw "teste de snapshot staged falhou" }

$mapTests = Join-Path $root "scripts\tests\module-map.tests.ps1"
$mapOutput = (& $scriptHost -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $mapTests -Quiet 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $mapOutput) { throw "teste do MODULE-MAP falhou" }

$codeMapTests = Join-Path $root "scripts\tests\code-map.tests.ps1"
$codeMapOutput = (& $scriptHost -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $codeMapTests -Quiet 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $codeMapOutput) { throw "teste do roteador de código falhou" }
$contextTests = Join-Path $root "scripts\tests\context-budget.tests.ps1"
$contextOutput = (& $scriptHost -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $contextTests -Quiet 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $contextOutput) { throw "teste do orçamento de contexto falhou" }

$bootstrapRoot = Join-Path ([IO.Path]::GetTempPath()) ("sig-bootstrap-test-" + [Guid]::NewGuid().ToString("N"))
$bootstrapEvidenceRelative = "build\bootstrap-failure.json"
$bootstrapEvidencePath = Join-Path $bootstrapRoot $bootstrapEvidenceRelative
New-Item -ItemType Directory -Force -Path (Join-Path $bootstrapRoot "scripts") | Out-Null
try {
    Copy-Item -LiteralPath $harness -Destination (Join-Path $bootstrapRoot "scripts\validate-agent-harness.ps1") -Force
    Set-Content -LiteralPath (Join-Path $bootstrapRoot ".gitignore") -Value "build/" -Encoding ascii
    & git -C $bootstrapRoot init -q *> $null
    $bootstrapOutput = (& $scriptHost -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File (Join-Path $bootstrapRoot "scripts\validate-agent-harness.ps1") -Quiet -Json -EvidencePath $bootstrapEvidenceRelative 2>&1 | Out-String).Trim()
    if ([int]$LASTEXITCODE -ne 2) { throw "falha de bootstrap não preservou exit code 2" }
    $bootstrapResult = $bootstrapOutput | ConvertFrom-Json
    if ($bootstrapResult.status -ne "fail" -or $bootstrapResult.failures[0].name -ne "diagnostics-module") { throw "envelope de bootstrap inválido" }
    if (-not (Test-Path -LiteralPath $bootstrapEvidencePath -PathType Leaf)) { throw "falha de bootstrap não gerou evidência" }
} finally {
    Remove-Item -LiteralPath $bootstrapRoot -Recurse -Force -ErrorAction SilentlyContinue
}

$safeEvidence = "build\harness-test-evidence.json"
$safeEvidencePath = Join-Path $root $safeEvidence
Remove-Item -LiteralPath $safeEvidencePath -Force -ErrorAction SilentlyContinue
$safeResult = Invoke-Gate @("-Quiet", "-Json", "-EvidencePath", $safeEvidence)
if ($safeResult.ExitCode -ne 0 -or -not (Test-Path -LiteralPath $safeEvidencePath -PathType Leaf)) { throw "evidência em caminho ignorado foi rejeitada" }
Remove-Item -LiteralPath $safeEvidencePath -Force -ErrorAction SilentlyContinue

$unsafeEvidence = "scripts\harness-test-evidence.json"
$unsafeResult = Invoke-Gate @("-Quiet", "-Json", "-EvidencePath", $unsafeEvidence)
if ($unsafeResult.ExitCode -ne 2) { throw "evidência fora de caminho ignorado não foi bloqueada" }
Remove-Item -LiteralPath (Join-Path $root $unsafeEvidence) -Force -ErrorAction SilentlyContinue

$realHooksPathBefore = (& git -C $root config --local --get core.hooksPath 2>$null | Out-String).Trim()
$installerRoot = Join-Path ([IO.Path]::GetTempPath()) ("sig-installer-test-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path (Join-Path $installerRoot "scripts") | Out-Null
try {
    $installer = Join-Path $installerRoot "scripts\install-git-hooks.ps1"
    Copy-Item -LiteralPath (Join-Path $root "scripts\install-git-hooks.ps1") -Destination $installer -Force
    & git -C $installerRoot init -q *> $null
    foreach ($attempt in 1..2) {
        & $scriptHost -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $installer -Quiet
        if ($LASTEXITCODE -ne 0) { throw "instalador de hooks falhou na execução $attempt" }
    }
    $tempHooksPath = (& git -C $installerRoot config --local --get core.hooksPath 2>$null | Out-String).Trim()
    if ($tempHooksPath -ne ".githooks") { throw "instalador não configurou o fixture temporário" }
} finally {
    Remove-Item -LiteralPath $installerRoot -Recurse -Force -ErrorAction SilentlyContinue
}
$realHooksPathAfter = (& git -C $root config --local --get core.hooksPath 2>$null | Out-String).Trim()
if ($realHooksPathBefore -ne $realHooksPathAfter) { throw "teste do instalador alterou core.hooksPath do clone real" }

$hookPath = Join-Path $root ".githooks\pre-commit"
if (-not (Test-Path -LiteralPath $hookPath -PathType Leaf)) { throw "hook pre-commit versionado ausente" }
$hookTests = Join-Path $root "scripts\tests\pre-commit.tests.ps1"
$hookOutput = (& $scriptHost -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $hookTests -Quiet 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $hookOutput) { throw "teste do hook via Git falhou" }

function Invoke-HarnessJson {
    param([string]$Repo, [string[]]$Arguments)
    $output = (& $scriptHost -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File (Join-Path $Repo "scripts\validate-agent-harness.ps1") @Arguments 2>&1 | Out-String).Trim()
    [pscustomobject]@{ ExitCode = [int]$LASTEXITCODE; Output = $output }
}

$hygieneRoot = Join-Path ([IO.Path]::GetTempPath()) ("sig-hygiene-test-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path (Join-Path $hygieneRoot "scripts") | Out-Null
try {
    Copy-Item -LiteralPath $harness -Destination (Join-Path $hygieneRoot "scripts\validate-agent-harness.ps1") -Force
    Copy-Item -LiteralPath (Join-Path $root "scripts\check-staged-snapshot.ps1") -Destination (Join-Path $hygieneRoot "scripts\check-staged-snapshot.ps1") -Force
    Copy-Item -LiteralPath (Join-Path $root "scripts\check-module-map.ps1") -Destination (Join-Path $hygieneRoot "scripts\check-module-map.ps1") -Force
    Copy-Item -LiteralPath (Join-Path $root "scripts\check-code-map.ps1") -Destination (Join-Path $hygieneRoot "scripts\check-code-map.ps1") -Force
    Copy-Item -LiteralPath (Join-Path $root "scripts\check-context-budget.ps1") -Destination (Join-Path $hygieneRoot "scripts\check-context-budget.ps1") -Force
    New-Item -ItemType Directory -Force -Path (Join-Path $hygieneRoot "scripts\lib") | Out-Null
    Copy-Item -LiteralPath (Join-Path $root "scripts\lib\diagnostics.ps1") -Destination (Join-Path $hygieneRoot "scripts\lib\diagnostics.ps1") -Force
    # Fixture de higiene: sem codigo de producao e SEM mapa. Copiar o MODULE-MAP.md
    # real aqui deixaria o mapa incongruente com a arvore (sem os destinos das
    # rotas) e derrubaria a etapa code-map antes das assercoes de higiene.
    & git -C $hygieneRoot init -q *> $null
    & git -C $hygieneRoot config user.email "sig-tests@example.invalid" *> $null
    & git -C $hygieneRoot config user.name "SIG tests" *> $null
    Set-Content -LiteralPath (Join-Path $hygieneRoot "AGENTS.md") -Value "# fixture" -Encoding ascii
    Set-Content -LiteralPath (Join-Path $hygieneRoot ".ignore") -Value @("# fixture: nada a ignorar", "build/") -Encoding ascii
    & git -C $hygieneRoot add --all *> $null
    & git -C $hygieneRoot -c user.email="sig-tests@example.invalid" -c user.name="SIG tests" commit -qm init *> $null
    Push-Location $hygieneRoot
    try {
        $previous = $env:SIG_HARNESS_IN_SELF_TEST
        $env:SIG_HARNESS_IN_SELF_TEST = "1"
        try {
            Set-Content -LiteralPath (Join-Path $hygieneRoot "ok.txt") -Value "ok" -Encoding ascii
            & git -C $hygieneRoot add ok.txt *> $null
            $hygienePass = Invoke-HarnessJson -Repo $hygieneRoot -Arguments @("-Staged", "-Quiet", "-Json")
            if ($hygienePass.ExitCode -ne 0) { throw "repo-hygiene bloqueou arquivo legitimo na raiz" }
            $hygienePassResult = $hygienePass.Output | ConvertFrom-Json
            if (-not ($hygienePassResult.steps | Where-Object { $_.name -eq "repo-hygiene" })) { throw "etapa repo-hygiene ausente no caso positivo" }
            & git -C $hygieneRoot reset -q *> $null
            Remove-Item -LiteralPath (Join-Path $hygieneRoot "ok.txt") -Force -ErrorAction SilentlyContinue
            New-Item -ItemType Directory -Force -Path (Join-Path $hygieneRoot "docs\copia") | Out-Null
            Set-Content -LiteralPath (Join-Path $hygieneRoot "docs\copia\AGENTS.md") -Value "# copia" -Encoding ascii
            & git -C $hygieneRoot add docs/copia/AGENTS.md *> $null
            $hygieneNested = Invoke-HarnessJson -Repo $hygieneRoot -Arguments @("-Staged", "-Quiet", "-Json")
            if ($hygieneNested.ExitCode -ne 2) { throw "repo-hygiene nao bloqueou AGENTS.md aninhado" }
            $hygieneNestedResult = $hygieneNested.Output | ConvertFrom-Json
            if ($hygieneNestedResult.failures[0].name -ne "repo-hygiene") { throw "falha esperada de repo-hygiene nao reportada" }
            & git -C $hygieneRoot reset -q *> $null
            Remove-Item -LiteralPath (Join-Path $hygieneRoot "docs") -Recurse -Force -ErrorAction SilentlyContinue
            Set-Content -LiteralPath (Join-Path $hygieneRoot ".hermes-tmp-teste.log") -Value "x" -Encoding ascii
            & git -C $hygieneRoot add .hermes-tmp-teste.log *> $null
            $hygieneLog = Invoke-HarnessJson -Repo $hygieneRoot -Arguments @("-Staged", "-Quiet", "-Json")
            if ($hygieneLog.ExitCode -ne 2) { throw "repo-hygiene nao bloqueou log na raiz" }
            $hygieneLogResult = $hygieneLog.Output | ConvertFrom-Json
            if ($hygieneLogResult.failures[0].name -ne "repo-hygiene") { throw "falha de log na raiz nao reportada como repo-hygiene" }
        } finally {
            if ($null -eq $previous) { Remove-Item Env:SIG_HARNESS_IN_SELF_TEST -ErrorAction SilentlyContinue } else { $env:SIG_HARNESS_IN_SELF_TEST = $previous }
        }
    } finally {
        Pop-Location
    }
} finally {
    Remove-Item -LiteralPath $hygieneRoot -Recurse -Force -ErrorAction SilentlyContinue
}

$selfTestRoot = Join-Path ([IO.Path]::GetTempPath()) ("sig-selftest-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path (Join-Path $selfTestRoot "scripts\tests") | Out-Null
try {
    Copy-Item -LiteralPath $harness -Destination (Join-Path $selfTestRoot "scripts\validate-agent-harness.ps1") -Force
    Copy-Item -LiteralPath (Join-Path $root "scripts\check-staged-snapshot.ps1") -Destination (Join-Path $selfTestRoot "scripts\check-staged-snapshot.ps1") -Force
    Copy-Item -LiteralPath (Join-Path $root "scripts\check-module-map.ps1") -Destination (Join-Path $selfTestRoot "scripts\check-module-map.ps1") -Force
    Copy-Item -LiteralPath (Join-Path $root "scripts\check-code-map.ps1") -Destination (Join-Path $selfTestRoot "scripts\check-code-map.ps1") -Force
    Copy-Item -LiteralPath (Join-Path $root "scripts\check-context-budget.ps1") -Destination (Join-Path $selfTestRoot "scripts\check-context-budget.ps1") -Force
    New-Item -ItemType Directory -Force -Path (Join-Path $selfTestRoot "scripts\lib") | Out-Null
    Copy-Item -LiteralPath (Join-Path $root "scripts\lib\diagnostics.ps1") -Destination (Join-Path $selfTestRoot "scripts\lib\diagnostics.ps1") -Force
    # Fixture de harness-self-tests: tambem sem codigo/mapa reais (foco no gate).
    & git -C $selfTestRoot init -q *> $null
    & git -C $selfTestRoot config user.email "sig-tests@example.invalid" *> $null
    & git -C $selfTestRoot config user.name "SIG tests" *> $null
    Set-Content -LiteralPath (Join-Path $selfTestRoot "AGENTS.md") -Value "# fixture" -Encoding ascii
    Set-Content -LiteralPath (Join-Path $selfTestRoot ".ignore") -Value @("# fixture: nada a ignorar", "build/") -Encoding ascii
    & git -C $selfTestRoot add --all *> $null
    & git -C $selfTestRoot -c user.email="sig-tests@example.invalid" -c user.name="SIG tests" commit -qm init *> $null
    Push-Location $selfTestRoot
    try {
        $previousGuard = $env:SIG_HARNESS_IN_SELF_TEST
        Remove-Item Env:SIG_HARNESS_IN_SELF_TEST -ErrorAction SilentlyContinue
        try {
            Set-Content -LiteralPath (Join-Path $selfTestRoot "scripts\tests\validate-agent-harness.tests.ps1") -Value @("`$sentinel = Join-Path (Split-Path -Parent `$PSScriptRoot) 'self_test_ran.flag'", "[IO.File]::WriteAllText(`$sentinel, 'ran')", "exit 0") -Encoding ascii
            Set-Content -LiteralPath (Join-Path $selfTestRoot "scripts\dummy.ps1") -Value "# dummy" -Encoding ascii
            & git -C $selfTestRoot add scripts/dummy.ps1 scripts/tests/validate-agent-harness.tests.ps1 *> $null
            $selfPass = Invoke-HarnessJson -Repo $selfTestRoot -Arguments @("-Staged", "-Quiet", "-Json")
            if ($selfPass.ExitCode -ne 0) { throw "harness-self-tests bloqueou caso positivo: $($selfPass.Output)" }
            $selfPassResult = $selfPass.Output | ConvertFrom-Json
            if (-not ($selfPassResult.steps | Where-Object { $_.name -eq "harness-self-tests" })) { throw "etapa harness-self-tests ausente no caso positivo" }
            if (-not (Test-Path -LiteralPath (Join-Path $selfTestRoot "scripts\self_test_ran.flag") -PathType Leaf)) { throw "stub de self-test nao foi executado" }
            & git -C $selfTestRoot reset -q *> $null
            Remove-Item -LiteralPath (Join-Path $selfTestRoot "scripts\dummy.ps1") -Force -ErrorAction SilentlyContinue
            Remove-Item -LiteralPath (Join-Path $selfTestRoot "scripts\self_test_ran.flag") -Force -ErrorAction SilentlyContinue
            Set-Content -LiteralPath (Join-Path $selfTestRoot "scripts\tests\validate-agent-harness.tests.ps1") -Value "exit 1" -Encoding ascii
            Set-Content -LiteralPath (Join-Path $selfTestRoot "scripts\dummy2.ps1") -Value "# dummy2" -Encoding ascii
            & git -C $selfTestRoot add scripts/dummy2.ps1 scripts/tests/validate-agent-harness.tests.ps1 *> $null
            $selfFail = Invoke-HarnessJson -Repo $selfTestRoot -Arguments @("-Staged", "-Quiet", "-Json")
            if ($selfFail.ExitCode -eq 0) { throw "harness-self-tests nao propagou falha do stub" }
            $selfFailResult = $selfFail.Output | ConvertFrom-Json
            if ($selfFailResult.failures[0].name -ne "harness-self-tests") { throw "falha esperada de harness-self-tests nao reportada" }
        } finally {
            if ($null -eq $previousGuard) { Remove-Item Env:SIG_HARNESS_IN_SELF_TEST -ErrorAction SilentlyContinue } else { $env:SIG_HARNESS_IN_SELF_TEST = $previousGuard }
        }
    } finally {
        Pop-Location
    }
} finally {
    Remove-Item -LiteralPath $selfTestRoot -Recurse -Force -ErrorAction SilentlyContinue
}

if (-not $Quiet) { Write-Output "OK: contratos do gate, EvidencePath, instalador e hook" }
exit 0
