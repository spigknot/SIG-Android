# Garante que todo fonte de produção esteja no MODULE-MAP.md, com KDoc de
# cabeçalho, e que o mapa não cite arquivo inexistente.
param(
    [string]$RepositoryRoot = "",
    [switch]$Quiet,
    [switch]$Json
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

if ([string]::IsNullOrWhiteSpace($RepositoryRoot)) {
    $RepositoryRoot = Split-Path -Parent $PSScriptRoot
}

$root = (Resolve-Path -LiteralPath $RepositoryRoot).Path
$mapPath = Join-Path $root "MODULE-MAP.md"
$sourceRoot = "app/src/main/java/br/gov/sp/pcsp/launcher/"
$preview = 10

# KDoc é o bloco /** ... */ imediatamente acima da primeira declaração de topo.
function Test-HasTopLevelKdoc {
    param([string]$Path)
    $lines = @(Get-Content -LiteralPath $Path)
    $declPattern = '^(?:@\w+(?:\([^)]*\))?\s+)*(?:public |internal |private |protected |abstract |open |sealed |data |enum |annotation |value |inline |suspend |external |expect |actual |const |lateinit |tailrec |operator |infix |crossinline |noinline |vararg |reified )*(?:class|object|interface|fun|val|var|typealias)\b'
    $declIndex = -1
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match $declPattern) { $declIndex = $i; break }
    }
    if ($declIndex -lt 0) { return $true }
    $j = $declIndex - 1
    while ($j -ge 0 -and ($lines[$j].Trim() -eq "" -or $lines[$j].TrimStart().StartsWith("@"))) { $j-- }
    if ($j -lt 0 -or -not $lines[$j].TrimEnd().EndsWith("*/")) { return $false }
    $k = $j
    while ($k -ge 0 -and -not $lines[$k].TrimStart().StartsWith("/*")) { $k-- }
    return ($k -ge 0 -and $lines[$k].TrimStart().StartsWith("/**"))
}

function Write-Failure {
    param([string]$Diagnostic, [int]$SourceCount = 0)
    $result = [ordered]@{
        contract     = "sig-module-map/v1"
        status       = "fail"
        exitCode     = 2
        sourceCount  = $SourceCount
        mappedCount  = 0
        missingCount = 0
        staleCount   = 0
        noKdocCount  = 0
        comparison   = "production-sources-vs-MODULE-MAP.md"
        diagnostic   = $Diagnostic
    }
    if ($Json) { $result | ConvertTo-Json -Depth 5 -Compress }
    elseif (-not $Quiet) { [Console]::Error.WriteLine(("commit bloqueado: {0}" -f $Diagnostic)) }
    exit 2
}

$sourcesRaw = (& git -C $root -c core.safecrlf=false ls-files --cached --others --exclude-standard -- $sourceRoot 2>$null | Out-String).Trim()
$gitExitCode = if ($null -eq $LASTEXITCODE) { 0 } else { [int]$LASTEXITCODE }

if ($gitExitCode -ne 0) {
    Write-Failure -Diagnostic "não foi possível listar os fontes de produção via git"
}

$sourcePaths = @(
    if (-not [string]::IsNullOrWhiteSpace($sourcesRaw)) {
        $sourcesRaw -split "\r?\n" |
            Where-Object { -not [string]::IsNullOrWhiteSpace($_) } |
            Where-Object { $_ -match '\.(kt|java)$' }
    }
) | Sort-Object -Unique

$sources = @($sourcePaths | ForEach-Object { Split-Path -Leaf $_ })

# Repositório sem fontes de produção (ex.: fixture de teste do hook): invariante vazia.
if (@($sources).Count -eq 0) {
    $empty = [ordered]@{
        contract     = "sig-module-map/v1"
        status       = "pass"
        exitCode     = 0
        sourceCount  = 0
        mappedCount  = 0
        missingCount = 0
        staleCount   = 0
        noKdocCount  = 0
        comparison   = "production-sources-vs-MODULE-MAP.md"
        note         = "nenhum fonte de produção no índice"
    }
    if ($Json) { $empty | ConvertTo-Json -Depth 5 -Compress }
    elseif (-not $Quiet) { Write-Output "PASS: nenhum fonte de produção no índice" }
    exit 0
}

if (-not (Test-Path -LiteralPath $mapPath -PathType Leaf)) {
    Write-Failure -Diagnostic "MODULE-MAP.md ausente na raiz do repositório" -SourceCount @($sources).Count
}

$mapText = Get-Content -LiteralPath $mapPath -Raw
# Sem Sort-Object -Unique: a segunda linha do mesmo basename precisa aparecer.
$mappedAll = @(
    [regex]::Matches($mapText, '^\|\s*`([A-Za-z0-9_]+\.(?:kt|java))`', [System.Text.RegularExpressions.RegexOptions]::Multiline) |
        ForEach-Object { $_.Groups[1].Value }
)
$duplicate = @(
    $mappedAll | Group-Object | Where-Object { $_.Count -gt 1 } |
        ForEach-Object { "{0} (x{1})" -f $_.Name, $_.Count } | Sort-Object
)
$mapped = @($mappedAll | Sort-Object -Unique)

$sourceSet = New-Object System.Collections.Generic.HashSet[string] ([StringComparer]::OrdinalIgnoreCase)
foreach ($name in $sources) { [void]$sourceSet.Add($name) }
$mappedSet = New-Object System.Collections.Generic.HashSet[string] ([StringComparer]::OrdinalIgnoreCase)
foreach ($name in $mapped) { [void]$mappedSet.Add($name) }

$missing = @($sources | Where-Object { -not $mappedSet.Contains($_) } | Sort-Object)
$stale = @($mapped | Where-Object { -not $sourceSet.Contains($_) } | Sort-Object)

# Fonte rastreada que sumiu do disco sem stage: `git ls-files --cached` continua
# listando, então o skip de KDoc a esconderia. É ausência, não "sem KDoc".
$absent = @(
    $sourcePaths | Where-Object { -not (Test-Path -LiteralPath (Join-Path $root $_) -PathType Leaf) } |
        ForEach-Object { Split-Path -Leaf $_ } | Sort-Object
)

# Dois caminhos distintos com o mesmo basename: o mapa cita o nome, então o
# contrato é ambíguo por construção — sinaliza em vez de fingir cobertura.
$collisions = @(
    $sourcePaths | Group-Object { Split-Path -Leaf $_ } |
        Where-Object { @($_.Group | Sort-Object -Unique).Count -gt 1 }
)
$ambiguous = @($collisions | ForEach-Object { $_.Name } | Sort-Object)

$noKdoc = @(
    @(
        foreach ($relative in $sourcePaths) {
            $full = Join-Path $root $relative
            if (Test-Path -LiteralPath $full -PathType Leaf) {
                if (-not (Test-HasTopLevelKdoc -Path $full)) { Split-Path -Leaf $relative }
            }
        }
    ) | Sort-Object
)

$ok = ($missing.Count -eq 0 -and $stale.Count -eq 0 -and $noKdoc.Count -eq 0 -and
    $absent.Count -eq 0 -and $duplicate.Count -eq 0 -and $ambiguous.Count -eq 0)
$status = if ($ok) { "pass" } else { "fail" }
$exitCode = if ($ok) { 0 } else { 2 }

$result = [ordered]@{
    contract       = "sig-module-map/v1"
    status         = $status
    exitCode       = $exitCode
    sourceCount    = @($sources).Count
    mappedCount    = @($mapped).Count
    missingCount   = $missing.Count
    staleCount     = $stale.Count
    noKdocCount    = $noKdoc.Count
    absentCount    = $absent.Count
    duplicateCount = $duplicate.Count
    ambiguousCount = $ambiguous.Count
    missing        = @($missing | Select-Object -First $preview)
    stale          = @($stale | Select-Object -First $preview)
    noKdoc         = @($noKdoc | Select-Object -First $preview)
    absent         = @($absent | Select-Object -First $preview)
    duplicate      = @($duplicate | Select-Object -First $preview)
    ambiguous      = @($ambiguous | Select-Object -First $preview)
    comparison     = "production-sources-vs-MODULE-MAP.md"
}

if ($Json) {
    $result | ConvertTo-Json -Depth 5 -Compress
} elseif (-not $Quiet) {
    if ($status -eq "pass") {
        Write-Output ("PASS: MODULE-MAP.md cobre os {0} fontes de produção, todos com KDoc" -f @($sources).Count)
    } else {
        if ($missing.Count -gt 0) {
            [Console]::Error.WriteLine(("commit bloqueado: {0} fonte(s) de produção fora do MODULE-MAP.md: {1}" -f $missing.Count, (($missing | Select-Object -First $preview) -join ", ")))
        }
        if ($stale.Count -gt 0) {
            [Console]::Error.WriteLine(("commit bloqueado: MODULE-MAP.md cita {0} arquivo(s) inexistente(s): {1}" -f $stale.Count, (($stale | Select-Object -First $preview) -join ", ")))
        }
        if ($noKdoc.Count -gt 0) {
            [Console]::Error.WriteLine(("commit bloqueado: {0} fonte(s) sem KDoc acima da primeira declaração: {1}" -f $noKdoc.Count, (($noKdoc | Select-Object -First $preview) -join ", ")))
        }
        if ($absent.Count -gt 0) {
            [Console]::Error.WriteLine(("commit bloqueado: {0} fonte(s) rastreado(s) sem arquivo no disco (removido sem stage): {1}" -f $absent.Count, (($absent | Select-Object -First $preview) -join ", ")))
        }
        if ($duplicate.Count -gt 0) {
            [Console]::Error.WriteLine(("commit bloqueado: {0} basename(s) com linha duplicada no MODULE-MAP.md: {1}" -f $duplicate.Count, (($duplicate | Select-Object -First $preview) -join ", ")))
        }
        if ($ambiguous.Count -gt 0) {
            [Console]::Error.WriteLine(("commit bloqueado: {0} basename(s) ambíguo(s) — mesmo nome em caminhos distintos: {1}" -f $ambiguous.Count, (($ambiguous | Select-Object -First $preview) -join ", ")))
        }
    }
}

exit $exitCode
