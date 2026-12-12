# R02-05: inventário exato do r2-models.sha256 — fixture positiva e falsos negativos.
# Offline puro: sem rede, sem Gradle. Roda com dot-source da implementação.
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$impl = Join-Path $repoRoot 'scripts/check-r2-models-manifest.ps1'
. $impl

function Assert-True($cond, $msg) { if (-not $cond) { throw "ASSERT: $msg" } }

function New-FixtureManifest {
    param([string]$Name, [scriptblock]$Mutate)
    $dir = Join-Path $env:TEMP ("r02-inventory-" + $Name + "-" + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force $dir | Out-Null
    $src = Join-Path $repoRoot '.github/r2-models.sha256'
    $lines = @(Get-Content $src)
    if ($Mutate) { $lines = @(& $Mutate $lines) }
    $path = Join-Path $dir 'r2-models.sha256'
    $lines | Set-Content -Encoding UTF8 $path
    return $path
}

function Invoke-Check($manifestPath) {
    return @(Invoke-R02InventoryCheck -ManifestPath $manifestPath -RepoRoot $repoRoot)
}

Describe 'R02-05 inventario exato' {

    It 'fixture positiva real: 4 legadas + 28 do catalogo conferem' {
        $errors = Invoke-Check (Join-Path $repoRoot '.github/r2-models.sha256')
        Assert-True ($errors.Count -eq 0) "sem erros (real: $($errors -join '; '))"
    }

    It 'remocao de linha ASR e detectada como ausente' {
        $path = New-FixtureManifest 'removal' {
            param($lines) $lines | Where-Object { $_ -notmatch 'asr-local/v1/tagarela' }
        }
        $errors = Invoke-Check $path
        Assert-True ($errors -match 'ausente.*tagarela/int8/encoder' -or $errors -match 'missing') "erro de ausencia: $($errors -join '; ')"
    }

    It 'remocao de legado e detectada' {
        $path = New-FixtureManifest 'removal-legacy' {
            param($lines) $lines | Where-Object { $_ -notmatch 'whisper/ggml-silero' }
        }
        $errors = Invoke-Check $path
        Assert-True ($errors.Count -ge 1) "legado removido deve falhar"
    }

    It 'duplicacao de linha e detectada' {
        $path = New-FixtureManifest 'dup' {
            param($lines) @($lines) + $lines[5]
        }
        $errors = Invoke-Check $path
        Assert-True (($errors -join ' ') -match 'duplicad') "erro de duplicata: $($errors -join '; ')"
    }

    It 'SHA trocado entre chaves e detectado por chave' {
        $path = New-FixtureManifest 'swap' {
            param($lines)
            $a = $lines[0] -split '  '; $b = $lines[1] -split '  '
            $lines[0] = "$($b[0])  $($a[1])"; $lines[1] = "$($a[0])  $($b[1])"
            $lines
        }
        $errors = Invoke-Check $path
        Assert-True (($errors -join ' ') -match 'diverg') "erro de hash: $($errors -join '; ')"
    }

    It 'linha extra e prefixo errado sao detectados' {
        $path = New-FixtureManifest 'extra' {
            param($lines) @($lines) + ('f' * 64 + '  asr-local/v1/extra.bin')
        }
        $errors = Invoke-Check $path
        Assert-True (($errors -join ' ') -match 'extra') "erro de extra: $($errors -join '; ')"

        $path2 = New-FixtureManifest 'prefix' {
            param($lines) $lines -replace 'asr-local/v1/benchmark', 'asr-local/v99/benchmark'
        }
        $errors2 = Invoke-Check $path2
        Assert-True ($errors2.Count -ge 2) "prefixo errado: ausente+extra ($($errors2 -join '; '))"
    }
}
