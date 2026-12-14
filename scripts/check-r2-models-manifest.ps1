<#
.SYNOPSIS
    Valida OFFLINE o conjunto exato de .github/r2-models.sha256 (R02-05):
    4 chaves legadas pinadas + 28 chaves do catalogo ASR local com prefixo
    asr-local/v1/, hash conferido por chave, sem duplicatas/ausentes/extras.

.DESCRIPTION
    A ancora e externa ao manifesto (nunca compara o manifesto consigo
    mesmo): as 4 legadas sao pinos historicos deste script e as 28 do ASR
    vem de app/src/main/assets/local_asr/catalog-v1.json (hash fixado no
    APK). Falha (exit 1) em: linha malformada, chave duplicada, ausente,
    extra ou SHA divergente. Sem rede.
#>
[CmdletBinding()]
param(
    [string]$ManifestPath = '.github/r2-models.sha256',
    [string]$CatalogPath = 'app/src/main/assets/local_asr/catalog-v1.json',
    [string]$RepoRoot = (Get-Location).Path
)

function Get-R02LegacyExpected {
    return @{
        'hymt2/Hy-MT2-1.8B-Q4_K_M.gguf' = 'dc5f44fcf1fa496ee7ad725982c0c8c553a4de00259b53af84c4b89fb0c06699'
        'hymt2/Hy-MT2-1.8B-Q6_K.gguf' = 'd98fe604dec1f28f58f80d7d560f7177e584d3b8e5835862687660e5ff97cb40'
        'hymt2/Hy-MT2-1.8B-1.25Bit.gguf' = 'cc497fe8f033b52b3b8b00a7669e9661435432f9d4cd43f7ed24400c01507a93'
        'whisper/ggml-silero-v6.2.0.bin' = '2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987'
    }
}

function Invoke-R02InventoryCheck {
    param(
        [Parameter(Mandatory=$true)][string]$ManifestPath,
        [string]$CatalogPath = 'app/src/main/assets/local_asr/catalog-v1.json',
        [hashtable]$LegacyExpected = $null,
        [string]$RepoRoot = (Get-Location).Path
    )
    $errors = [System.Collections.Generic.List[string]]::new()
    if ($null -eq $LegacyExpected) { $LegacyExpected = Get-R02LegacyExpected }

    $expected = @{}
    foreach ($key in $LegacyExpected.Keys) { $expected[$key] = [string]$LegacyExpected[$key] }

    $catalogFull = if ([System.IO.Path]::IsPathRooted($CatalogPath)) {
        $CatalogPath
    } else {
        Join-Path $RepoRoot $CatalogPath
    }
    if (-not (Test-Path $catalogFull)) {
        $errors.Add("catalogo ausente: $catalogFull")
        return $errors.ToArray()
    }
    try {
        $catalog = Get-Content -Raw -Encoding UTF8 $catalogFull | ConvertFrom-Json
        foreach ($file in $catalog.files) {
            $expected["asr-local/v1/$($file.key)"] = [string]$file.sha256
        }
    } catch {
        $errors.Add("catalogo invalido: $($_.Exception.Message)")
        return $errors.ToArray()
    }

    if (-not (Test-Path $ManifestPath)) {
        $errors.Add("manifesto ausente: $ManifestPath")
        return $errors.ToArray()
    }
    $actual = @{}
    $lineNo = 0
    foreach ($rawLine in (Get-Content -Encoding UTF8 $ManifestPath)) {
        $lineNo++
        $line = $rawLine.Trim()
        if ($line -eq '') { continue }
        if ($line -notmatch '^([0-9a-f]{64})  (\S+)$') {
            $errors.Add("linha $lineNo malformada: $rawLine")
            continue
        }
        $sha = $Matches[1]; $path = $Matches[2]
        if ($actual.ContainsKey($path)) {
            $errors.Add("chave duplicada: $path")
            continue
        }
        $actual[$path] = $sha
    }
    foreach ($key in $expected.Keys) {
        if (-not $actual.ContainsKey($key)) {
            $errors.Add("ausente (missing): $key")
        } elseif ($actual[$key] -ne $expected[$key]) {
            $errors.Add("SHA divergente: $key")
        }
    }
    foreach ($key in $actual.Keys) {
        if (-not $expected.ContainsKey($key)) {
            $errors.Add("extra nao esperado: $key")
        }
    }
    return $errors.ToArray()
}

if ($MyInvocation.InvocationName -ne '.') {
    $checkErrors = @(Invoke-R02InventoryCheck -ManifestPath $ManifestPath -CatalogPath $CatalogPath -RepoRoot $RepoRoot)
    if ($checkErrors.Count -gt 0) {
        foreach ($err in $checkErrors) { Write-Output "R02-05-INVENTORY-FAIL $err"; Write-Error $err }
        exit 1
    }
    $total = ((Get-Content -Encoding UTF8 $ManifestPath) | Where-Object { $_.Trim() -ne '' }).Count
    $legacyCount = (Get-R02LegacyExpected).Count
    $asrCount = $total - $legacyCount
    Write-Output "R02-05-INVENTORY-OK total=$total legacy=$legacyCount asr=$asrCount"
    exit 0
}
