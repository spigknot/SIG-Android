# Contrato do MODULE-MAP: fonte sem linha no mapa, etiqueta órfã e fonte sem
# KDoc de cabeçalho bloqueiam.
param([switch]$Quiet)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$checker = Join-Path $root "scripts\check-module-map.ps1"
$scriptHost = (Get-Command pwsh.exe -ErrorAction SilentlyContinue).Source
if (-not $scriptHost) { $scriptHost = (Get-Command powershell.exe -ErrorAction Stop).Source }

function Invoke-Checker {
    param([string]$RepositoryRoot, [switch]$Json)
    $arguments = @("-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", $checker, "-RepositoryRoot", $RepositoryRoot)
    if ($Json) { $arguments += @("-Json") } else { $arguments += @("-Quiet") }
    $output = (& $scriptHost @arguments 2>&1 | Out-String).Trim()
    [pscustomobject]@{ ExitCode = [int]$LASTEXITCODE; Output = $output }
}

function New-MapFile {
    param([string]$Fixture, [string[]]$Names)
    $lines = @("# mapa de teste", "", "| Arquivo | Responsabilidade |", "|---|---|")
    foreach ($name in $Names) { $lines += ('| `' + $name + '` | responsabilidade |') }
    Set-Content -LiteralPath (Join-Path $Fixture "MODULE-MAP.md") -Value $lines -Encoding ascii
}

function Set-Source {
    param([string]$Dir, [string]$Name, [switch]$SemKdoc)
    $lines = @()
    if (-not $SemKdoc) { $lines += ('/** ' + $Name + ' de teste. */') }
    $lines += ("class " + [IO.Path]::GetFileNameWithoutExtension($Name))
    Set-Content -LiteralPath (Join-Path $Dir $Name) -Value $lines -Encoding ascii
}

$fixture = Join-Path ([IO.Path]::GetTempPath()) ("sig-map-test-" + [Guid]::NewGuid().ToString("N"))
$sourceDir = Join-Path $fixture "app\src\main\java\br\gov\sp\pcsp\launcher"

$emptyFixture = Join-Path ([IO.Path]::GetTempPath()) ("sig-map-empty-" + [Guid]::NewGuid().ToString("N"))
try {
    New-Item -ItemType Directory -Force -Path $emptyFixture | Out-Null
    & git -C $emptyFixture init -q *> $null
    # Repositório sem fontes: invariante vazia (protege o fixture do hook).
    $vacuous = Invoke-Checker -RepositoryRoot $emptyFixture -Json
    if ($vacuous.ExitCode -ne 0) { throw "repositório sem fontes deveria passar" }
} finally {
    Remove-Item -LiteralPath $emptyFixture -Recurse -Force -ErrorAction SilentlyContinue
}

try {
    New-Item -ItemType Directory -Force -Path $sourceDir | Out-Null
    Set-Source -Dir $sourceDir -Name "Alpha.kt"
    Set-Source -Dir $sourceDir -Name "Beta.kt"
    & git -C $fixture init -q *> $null
    & git -C $fixture add --all *> $null

    New-MapFile -Fixture $fixture -Names @("Alpha.kt", "Beta.kt")
    & git -C $fixture add --all *> $null

    $silent = Invoke-Checker -RepositoryRoot $fixture
    if ($silent.ExitCode -ne 0 -or $silent.Output) { throw "mapa completo deveria passar em silêncio: $($silent.Output)" }

    $complete = Invoke-Checker -RepositoryRoot $fixture -Json
    $completeResult = $complete.Output | ConvertFrom-Json
    if ($completeResult.status -ne "pass" -or $completeResult.sourceCount -ne 2 -or $completeResult.mappedCount -ne 2 -or $completeResult.noKdocCount -ne 0) { throw "envelope de mapa completo inválido" }

    Set-Source -Dir $sourceDir -Name "Gamma.kt" -SemKdoc
    & git -C $fixture add --all *> $null
    $missing = Invoke-Checker -RepositoryRoot $fixture -Json
    $missingResult = $missing.Output | ConvertFrom-Json
    if ($missing.ExitCode -ne 2 -or $missingResult.missingCount -ne 1 -or $missingResult.missing[0] -ne "Gamma.kt") { throw "fonte fora do mapa não foi bloqueada" }

    New-MapFile -Fixture $fixture -Names @("Alpha.kt", "Beta.kt", "Gamma.kt")
    & git -C $fixture add --all *> $null
    $noKdoc = Invoke-Checker -RepositoryRoot $fixture -Json
    $noKdocResult = $noKdoc.Output | ConvertFrom-Json
    if ($noKdoc.ExitCode -ne 2 -or $noKdocResult.noKdocCount -ne 1 -or $noKdocResult.noKdoc[0] -ne "Gamma.kt") { throw "fonte sem KDoc não foi bloqueada" }

    Set-Source -Dir $sourceDir -Name "Gamma.kt"
    & git -C $fixture add --all *> $null
    $recovered = Invoke-Checker -RepositoryRoot $fixture -Json
    if ($recovered.ExitCode -ne 0) { throw "fonte com KDoc adicionado deveria passar" }

    New-MapFile -Fixture $fixture -Names @("Alpha.kt", "Beta.kt", "Gamma.kt", "Zeta.kt")
    & git -C $fixture add --all *> $null
    $stale = Invoke-Checker -RepositoryRoot $fixture -Json
    $staleResult = $stale.Output | ConvertFrom-Json
    if ($stale.ExitCode -ne 2 -or $staleResult.staleCount -ne 1 -or $staleResult.stale[0] -ne "Zeta.kt") { throw "etiqueta órfã não foi bloqueada" }

    # Fonte de produção NÃO rastreada (WIP local, fora do índice) existe no disco:
    # mapeada não é órfã; fora do mapa continua bloqueando.
    Set-Source -Dir $sourceDir -Name "Delta.kt"
    New-MapFile -Fixture $fixture -Names @("Alpha.kt", "Beta.kt", "Gamma.kt", "Delta.kt")
    $untrackedMapped = Invoke-Checker -RepositoryRoot $fixture -Json
    $untrackedMappedResult = $untrackedMapped.Output | ConvertFrom-Json
    if ($untrackedMapped.ExitCode -ne 0 -or $untrackedMappedResult.sourceCount -ne 4 -or $untrackedMappedResult.staleCount -ne 0) { throw "fonte não rastreada mapeada foi tratada como órfã" }

    New-MapFile -Fixture $fixture -Names @("Alpha.kt", "Beta.kt", "Gamma.kt")
    $untrackedMissing = Invoke-Checker -RepositoryRoot $fixture -Json
    $untrackedMissingResult = $untrackedMissing.Output | ConvertFrom-Json
    if ($untrackedMissing.ExitCode -ne 2 -or $untrackedMissingResult.missingCount -ne 1 -or $untrackedMissingResult.missing[0] -ne "Delta.kt") { throw "fonte não rastreada fora do mapa não foi bloqueada" }
    Remove-Item -LiteralPath (Join-Path $sourceDir "Delta.kt") -Force

    New-MapFile -Fixture $fixture -Names @("Alpha.kt", "Beta.kt", "Gamma.kt")

    # --- duplicata: mesma linha duas vezes no mapa (basename repetido) bloqueia ---
    New-MapFile -Fixture $fixture -Names @("Alpha.kt", "Beta.kt", "Gamma.kt")
    $mapWithDup = Join-Path $fixture "MODULE-MAP.md"
    Add-Content -LiteralPath $mapWithDup -Value ('| `' + 'Alpha.kt' + '` | responsabilidade repetida |')
    & git -C $fixture add --all *> $null
    $dup = Invoke-Checker -RepositoryRoot $fixture -Json
    $dupResult = $dup.Output | ConvertFrom-Json
    if ($dup.ExitCode -ne 2 -or $dupResult.duplicateCount -lt 1 -or -not (@($dupResult.duplicate) -match '^Alpha\.kt')[0]) { throw "linha duplicada no mapa não foi bloqueada" }

    # --- ausente: fonte RASTREADA removida do disco (sem stage) bloqueia ---
    New-MapFile -Fixture $fixture -Names @("Alpha.kt", "Beta.kt", "Gamma.kt")
    & git -C $fixture add --all *> $null
    & git -C $fixture -c user.email="sig-tests@example.invalid" -c user.name="SIG tests" commit -qm base *> $null
    Remove-Item -LiteralPath (Join-Path $sourceDir "Gamma.kt") -Force
    $absent = Invoke-Checker -RepositoryRoot $fixture -Json
    $absentResult = $absent.Output | ConvertFrom-Json
    if ($absent.ExitCode -ne 2 -or $absentResult.absentCount -lt 1 -or @($absentResult.absent) -notcontains "Gamma.kt") { throw "fonte rastreada e fisicamente ausente não foi bloqueada" }
    # o KDoc não pode ser a desculpa: a ausência é reportada com contagem própria
    if ($absentResult.noKdocCount -ne 0 -and $absentResult.absentCount -lt 1) { throw "ausência reportada como KDoc" }
    Set-Source -Dir $sourceDir -Name "Gamma.kt"
    & git -C $fixture add --all *> $null
    if ((Invoke-Checker -RepositoryRoot $fixture -Json).ExitCode -ne 0) { throw "fonte restaurada deveria voltar a passar" }

    # --- colisão de basename (mesmo nome em dois caminhos) é AMBÍGUA, não erro de mapa ---
    $collisionRoot = Join-Path ([IO.Path]::GetTempPath()) ("sig-map-collision-" + [Guid]::NewGuid().ToString("N"))
    try {
        $dirA = Join-Path $collisionRoot "app\src\main\java\br\gov\sp\pcsp\launcher"
        $dirB = Join-Path $collisionRoot "app\src\main\java\br\gov\sp\pcsp\launcher\extra"
        New-Item -ItemType Directory -Force -Path $dirA, $dirB | Out-Null
        Set-Source -Dir $dirA -Name "Zeta.kt"
        Set-Source -Dir $dirB -Name "Zeta.kt"
        & git -C $collisionRoot init -q *> $null
        Set-Content -LiteralPath (Join-Path $collisionRoot "MODULE-MAP.md") -Value @("# mapa", "", "| Arquivo | Responsabilidade |", "|---|---|", "| `Zeta.kt` | responsabilidade |") -Encoding ascii
        & git -C $collisionRoot add --all *> $null
        $collision = Invoke-Checker -RepositoryRoot $collisionRoot -Json
        $collisionResult = $collision.Output | ConvertFrom-Json
        if ($collision.ExitCode -ne 2 -or @($collisionResult.ambiguous) -notcontains "Zeta.kt") { throw "colisão de basename não foi sinalizada como ambígua" }
    } finally {
        Remove-Item -LiteralPath $collisionRoot -Recurse -Force -ErrorAction SilentlyContinue
    }

    # Envelopes de sucesso continuam com o contrato antigo (não quebrar consumidores).
    $fresh = Invoke-Checker -RepositoryRoot $fixture -Json
    $freshResult = $fresh.Output | ConvertFrom-Json
    foreach ($field in 'contract', 'status', 'exitCode', 'sourceCount', 'mappedCount', 'missingCount', 'staleCount', 'noKdocCount', 'comparison') {
        if ($null -eq $freshResult.PSObject.Properties[$field]) { throw "envelope perdeu o campo $field" }
    }
    if ($freshResult.contract -ne "sig-module-map/v1") { throw "contrato do envelope mudou" }

    Remove-Item -LiteralPath (Join-Path $fixture "MODULE-MAP.md") -Force
    & git -C $fixture add --all *> $null
    $absent = Invoke-Checker -RepositoryRoot $fixture -Json
    if ($absent.ExitCode -ne 2) { throw "MODULE-MAP ausente com fontes presentes não foi bloqueado" }
} finally {
    Remove-Item -LiteralPath $fixture -Recurse -Force -ErrorAction SilentlyContinue
}

if (-not $Quiet) { Write-Output "OK: MODULE-MAP cobre fontes, exige KDoc e bloqueia órfãos" }
exit 0
