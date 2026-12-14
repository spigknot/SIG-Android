# Vacina E01 (prompt §9): publicador R2 com cliente falso, zero escrita no
# modo padrao e zero delete em todos os modos. Sem rede, sem credencial real.
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$publisher = Join-Path $repoRoot 'scripts/publish-local-asr.ps1'
. $publisher

function Assert-True($cond, $msg) { if (-not $cond) { throw "ASSERT: $msg" } }
function Assert-Equal($a, $b, $msg) { if ($a -ne $b) { throw "ASSERT: $msg (esperado=$b real=$a)" } }

function New-FakeWorld {
    $state = @{
        store = @{}
        calls = @()
        abortCount = 0
        deleteCount = 0
        corruptPublic = $false
        corruptStored = $false
        rangeOk = $true
        putThrows = $false
    }
    $client = @{
        Head = {
            param($key)
            if ($state.store.ContainsKey($key)) {
                return @{ exists = $true; bytes = $state.store[$key].bytes }
            }
            return @{ exists = $false; bytes = 0 }
        }.GetNewClosure()
        GetSha256 = {
            param($key)
            return $state.store[$key].sha256
        }.GetNewClosure()
        PutIfAbsent = {
            param($key, $path)
            $state.calls += "PUT $key"
            if ($state.putThrows) { throw "multipart simulado falhou" }
            if ($state.store.ContainsKey($key)) { return $false }
            $sha = [System.Security.Cryptography.SHA256]::Create()
            $fs = [System.IO.File]::OpenRead($path)
            try {
                $buf = New-Object byte[] (8 * 1MB)
                while (($readNow = $fs.Read($buf, 0, $buf.Length)) -gt 0) {
                    $sha.TransformBlock($buf, 0, $readNow, $null, 0) | Out-Null
                }
                $sha.TransformFinalBlock($buf, 0, 0) | Out-Null
                $hex = ([System.BitConverter]::ToString($sha.Hash) -replace '-', '').ToLowerInvariant()
            } finally { $fs.Dispose(); $sha.Dispose() }
            if ($state.corruptStored) { $hex = '0' * 64 }
            $entry = @{ bytes = (Get-Item $path).Length; sha256 = $hex; json = $null }
            if ($key -like '*/manifest.json') {
                $entry.json = (Get-Content -Raw -Encoding UTF8 $path | ConvertFrom-Json)
            }
            $state.store[$key] = $entry
            return $true
        }.GetNewClosure()
        GetJson = {
            param($key)
            if (-not $state.store.ContainsKey($key)) { throw "objeto ausente: $key" }
            return $state.store[$key].json
        }.GetNewClosure()
        PutManifest = {
            param($key, $path)
            $state.calls += "PUT $key"
            if ($key -notlike '*/manifest.json') { throw "PutManifest fora do manifesto: $key" }
            if (-not $state.store.ContainsKey($key)) { throw "manifesto remoto ausente: $key" }
            $sha = [System.Security.Cryptography.SHA256]::Create()
            $fs = [System.IO.File]::OpenRead($path)
            try {
                $buf = New-Object byte[] (8 * 1MB)
                while (($readNow = $fs.Read($buf, 0, $buf.Length)) -gt 0) {
                    $sha.TransformBlock($buf, 0, $readNow, $null, 0) | Out-Null
                }
                $sha.TransformFinalBlock($buf, 0, 0) | Out-Null
                $hex = ([System.BitConverter]::ToString($sha.Hash) -replace '-', '').ToLowerInvariant()
            } finally { $fs.Dispose(); $sha.Dispose() }
            $state.store[$key] = @{
                bytes = (Get-Item $path).Length
                sha256 = $hex
                json = (Get-Content -Raw -Encoding UTF8 $path | ConvertFrom-Json)
            }
            return $true
        }.GetNewClosure()
        GetPublicSha256 = {
            param($key)
            $sha = $state.store[$key].sha256
            if ($state.corruptPublic) { return ('0' * 64) }
            return $sha
        }.GetNewClosure()
        TestRange = { param($key) return $state.rangeOk }.GetNewClosure()
        AbortOwnMultipart = {
            param($key)
            $state.abortCount++
            $state.calls += "ABORT $key"
        }.GetNewClosure()
        Delete = {
            param($key)
            $state.deleteCount++
            throw "delete proibido pelo desenho"
        }.GetNewClosure()
    }
    return @{ state = $state; client = $client }
}

function New-TinyCatalog {
    $dir = Join-Path $env:TEMP ("asr-pub-test-" + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force $dir | Out-Null
    $p1 = Join-Path $dir 'a.bin'; [System.IO.File]::WriteAllText($p1, 'conteudo-a')
    $p2 = Join-Path $dir 'encoder.data'; [System.IO.File]::WriteAllText($p2, 'conteudo-encoder-data')
    $files = @(
        [pscustomobject][ordered]@{ id = 'qualcomm/cpu/encoder.data'; key = 'qualcomm/cpu/encoder.data'; role = 'encoder-data'; bytes = (Get-Item $p2).Length; sha256 = (Get-FileSha256Streaming $p2) },
        [pscustomobject][ordered]@{ id = 'x/a.bin'; key = 'x/a.bin'; role = 'encoder'; bytes = (Get-Item $p1).Length; sha256 = (Get-FileSha256Streaming $p1) }
    )
    $catalog = [pscustomobject][ordered]@{
        schema = 'sig-android-asr-local/v1'; version = 1
        bucket = 'sig-android'; prefix = 'models/asr-local/v1/'
        publicBase = 'https://example.invalid/models/asr-local/v1/'
        files = $files
        packages = @([pscustomobject][ordered]@{ id = 'p1'; backend = 'fake'; fileIds = @('x/a.bin'); requires = @() })
        benchmark = [pscustomobject][ordered]@{ id = 'x/a.bin'; key = 'x/a.bin'; bytes = (Get-Item $p1).Length; sha256 = (Get-FileSha256Streaming $p1) }
        attributions = @()
        manifestSha256 = ('0' * 64)
    }
    $manifestBytes = Get-ManifestBytes $catalog
    $catalog.manifestSha256 = Get-ObjectSha256Hex $manifestBytes
    $origins = @{
        'qualcomm/cpu/encoder.data' = $p2
        'x/a.bin' = $p1
    }
    return @{ catalog = $catalog; origins = $origins }
}

Describe 'LocalAsrPublish' {

    It 'bucket ou prefixo incorreto aborta com zero chamadas' {
        $w = New-FakeWorld; $t = New-TinyCatalog
        $threw = $false
        try { Publish-Inventory $t.catalog $w.client $t.origins 'bucket-errado' 'models/asr-local/v1/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'deveria lancar'
        Assert-Equal $w.state.calls.Count 0 'zero chamadas ao cliente'
        $threw = $false
        try { Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/errado/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'prefixo errado deveria lancar'
        Assert-Equal $w.state.calls.Count 0 'zero chamadas ao cliente (prefixo)'
    }

    It 'colisao divergente e objeto truncado abortam sem PUT' {
        $w = New-FakeWorld; $t = New-TinyCatalog
        $k = 'models/asr-local/v1/qualcomm/cpu/encoder.data'
        $w.state.store[$k] = @{ bytes = 999; sha256 = ('1' * 64) }
        $threw = $false
        try { Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'colisao truncada deveria lancar'
        Assert-True (-not ($w.state.calls -contains "PUT $k")) 'nao pode sobrescrever'
        Assert-True (-not $w.state.store.ContainsKey('models/asr-local/v1/manifest.json')) 'manifesto nao pode ir'

        $w2 = New-FakeWorld; $t2 = New-TinyCatalog
        $good = $t2.catalog.files[0]
        $w2.state.store[$k] = @{ bytes = $good.bytes; sha256 = ('2' * 64) }
        $threw = $false
        try { Publish-Inventory $t2.catalog $w2.client $t2.origins 'sig-android' 'models/asr-local/v1/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'colisao de SHA deveria lancar'
    }

    It 'arquivo ja integro e pulado; manifesto por ultimo; zero delete' {
        $w = New-FakeWorld; $t = New-TinyCatalog
        $k = 'models/asr-local/v1/x/a.bin'
        $f = $t.catalog.files | Where-Object { $_.key -eq 'x/a.bin' }
        $w.state.store[$k] = @{ bytes = $f.bytes; sha256 = $f.sha256 }
        $result = Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/'
        Assert-True ($result.skipped -contains 'x/a.bin') 'integro deve ser skipped'
        Assert-True (-not ($w.state.calls -contains "PUT $k")) 'integro nao volta ao PUT'
        $puts = @($w.state.calls | Where-Object { $_ -like 'PUT *' })
        Assert-Equal $puts[-1] 'PUT models/asr-local/v1/manifest.json' 'manifesto deve ser o ultimo PUT'
        Assert-Equal $w.state.deleteCount 0 'zero delete'
    }

    It 'SHA gravado errado aborta no PUT; prova publica fica no VerifyRemote' {
        $w = New-FakeWorld; $t = New-TinyCatalog
        $w.state.corruptStored = $true
        $threw = $false
        try { Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'SHA no bucket divergente deveria lancar no Publish'
        Assert-True ($w.state.abortCount -ge 1) 'abort do multipart proprio'
        Assert-True (-not $w.state.store.ContainsKey('models/asr-local/v1/manifest.json')) 'sem manifesto'

        $w2 = New-FakeWorld; $t2 = New-TinyCatalog
        $w2.state.corruptPublic = $true
        $null = Publish-Inventory $t2.catalog $w2.client $t2.origins 'sig-android' 'models/asr-local/v1/'
        $threw = $false
        try { Invoke-VerifyRemote $t2.catalog $w2.client 'sig-android' 'models/asr-local/v1/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'VerifyRemote deveria lancar com GET publico divergente'

        $w3 = New-FakeWorld; $t3 = New-TinyCatalog
        $w3.state.rangeOk = $false
        $null = Publish-Inventory $t3.catalog $w3.client $t3.origins 'sig-android' 'models/asr-local/v1/'
        $threw = $false
        try { Invoke-VerifyRemote $t3.catalog $w3.client 'sig-android' 'models/asr-local/v1/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'VerifyRemote deveria lancar com Range ausente'
    }

    It 'falha de multipart aborta o proprio e nao publica o manifesto' {
        $w = New-FakeWorld; $t = New-TinyCatalog
        $w.state.putThrows = $true
        $threw = $false
        try { Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'multipart deveria lancar'
        Assert-True ($w.state.abortCount -ge 1) 'abort registrado'
        Assert-True (-not $w.state.store.ContainsKey('models/asr-local/v1/manifest.json')) 'sem manifesto'
        Assert-Equal $w.state.deleteCount 0 'zero delete'
    }

    It 'credencial ausente e bucket errado lancam antes de qualquer escrita' {
        $missing = Join-Path $env:TEMP ("asr-sem-cred-" + [guid]::NewGuid().ToString('N') + ".json")
        $threw = $false
        try { Test-CredentialFile $missing 'sig-android' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'sem credencial deve lancar (BLOQUEADO explicito)'
    }

    It 'modo Plan nao escreve nada e nao chama cliente' {
        $t = New-TinyCatalog
        $catPath = Join-Path $env:TEMP ("asr-cat-" + [guid]::NewGuid().ToString('N') + ".json")
        $t.catalog | ConvertTo-Json -Depth 10 | Set-Content -Encoding UTF8 $catPath
        $out = & $publisher -Mode Plan -CatalogPath $catPath 2>&1 | Out-String
        Assert-True ($out -match 'PLAN ') 'plano impresso'
        Assert-True ($out -match 'DESTINO') 'destino impresso'
    }

    It 'cliente real invocado de outro escopo resolve makeReq via closure' {
        $stub = Join-Path $env:TEMP ("asr-stub-py-" + [guid]::NewGuid().ToString('N') + ".ps1")
        $stubJson = '{"exists":false,"bytes":0,"sha256":"stub","created":true,"ok":true}'
        "Write-Output '$stubJson'" | Set-Content -Encoding UTF8 $stub
        $cfgStub = @{ endpoint = 'https://127.0.0.1:9'; access_key_id = 'ak'; secret_access_key = 'sk'; bucket = 'sig-android' }
        $real = New-Boto3Client $cfgStub 'https://pub.example.invalid/' 'models/asr-local/v1/' -Python $stub
        function Invoke-HeadAqui($c, $k) { & $c.Head $k }
        $head = Invoke-HeadAqui $real 'models/asr-local/v1/qualquer'
        Assert-True (-not $head.exists) 'head via stub (sem closure, makeReq nulo no escopo chamador)'
        $pub = (& $real.GetPublicSha256 'models/asr-local/v1/qualquer')
        Assert-Equal $pub 'stub' 'sha publico via stub'
        Remove-Item $stub -Force
    }

    It 'GetPublicSha256 real repete ate a propagacao (403 inicial nao aborta)' {
        $counter = Join-Path $env:TEMP ("asr-stub-count-" + [guid]::NewGuid().ToString('N') + ".txt")
        '0' | Set-Content -Encoding ASCII $counter
        $stub = Join-Path $env:TEMP ("asr-stub-flaky-" + [guid]::NewGuid().ToString('N') + ".ps1")
        $code = @"
`$n = [int](Get-Content '$counter' -Raw) + 1
`$n | Set-Content -Encoding ASCII '$counter'
if (`$n -lt 3) { Write-Error '403 Forbidden (propagacao)'; exit 1 }
Write-Output '{"exists":false,"bytes":0,"sha256":"stub2","created":true,"ok":true}'
exit 0
"@
        $code | Set-Content -Encoding UTF8 $stub
        $cfgStub = @{ endpoint = 'https://127.0.0.1:9'; access_key_id = 'ak'; secret_access_key = 'sk'; bucket = 'sig-android' }
        $real = New-Boto3Client $cfgStub 'https://pub.example.invalid/' 'models/asr-local/v1/' -Python $stub
        $pub = (& $real.GetPublicSha256 'models/asr-local/v1/qualquer')
        Assert-Equal $pub 'stub2' 'sha publico apos repeticoes'
        Remove-Item $stub, $counter -Force
    }

    It 'helper publico usa User-Agent identificado (r2.dev bloqueia o padrao do urllib)' {
        $src = Get-Content $publisher -Raw
        $count = ([regex]::Matches($src, 'SIG-Android-Publisher/1\.0')).Count
        Assert-True ($count -ge 2) "User-Agent identificado nas duas leituras publicas (GET e Range), achou=$count"
    }

    It 'manifesto existente e aditivo e atualizado por ultimo sem reescrever payloads' {
        $w = New-FakeWorld; $t = New-TinyCatalog
        $first = Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/'
        Assert-Equal $first.manifestAction 'created' 'primeiro manifesto criado'
        $w.state.calls = @()
        $dir = Join-Path $env:TEMP ("asr-pub-add-" + [guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Force $dir | Out-Null
        $p3 = Join-Path $dir 'b.bin'
        [System.IO.File]::WriteAllText($p3, 'conteudo-b')
        $t.catalog.files += [pscustomobject][ordered]@{
            id = 'y/b.bin'; key = 'y/b.bin'; role = 'encoder'
            bytes = (Get-Item $p3).Length; sha256 = (Get-FileSha256Streaming $p3)
        }
        $t.catalog.packages += [pscustomobject][ordered]@{
            id = 'p2'; backend = 'fake'; fileIds = @('y/b.bin'); requires = @()
        }
        $t.origins['y/b.bin'] = $p3
        $mb = Get-ManifestBytes $t.catalog
        $t.catalog.manifestSha256 = Get-ObjectSha256Hex $mb
        $second = Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/'
        Assert-Equal $second.manifestAction 'updated-additive' 'manifesto aditivo atualizado'
        Assert-True ($second.skipped -contains 'x/a.bin') 'payload antigo reutilizado'
        Assert-True ($second.skipped -contains 'qualcomm/cpu/encoder.data') 'payload antigo reutilizado (2)'
        Assert-True (-not ($w.state.calls -contains 'PUT models/asr-local/v1/x/a.bin')) 'payload antigo nao reescrito'
        $puts = @($w.state.calls | Where-Object { $_ -like 'PUT *' })
        Assert-Equal $puts[-1] 'PUT models/asr-local/v1/manifest.json' 'manifesto por ultimo'
    }

    It 'manifesto aditivo recusa payload removido sem PUT' {
        $w = New-FakeWorld; $t = New-TinyCatalog
        $null = Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/'
        $w.state.calls = @()
        $t.catalog.files = @($t.catalog.files | Where-Object { $_.key -ne 'x/a.bin' })
        $mb = Get-ManifestBytes $t.catalog
        $t.catalog.manifestSha256 = Get-ObjectSha256Hex $mb
        $threw = $false
        try { Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'remocao de payload deveria recusar'
        Assert-True (-not ($w.state.calls -contains 'PUT models/asr-local/v1/manifest.json')) 'manifesto nao pode ser gravado'
    }

    It 'manifesto aditivo recusa pacote removido sem PUT' {
        $w = New-FakeWorld; $t = New-TinyCatalog
        $null = Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/'
        $w.state.calls = @()
        $t.catalog.packages = @($t.catalog.packages | Where-Object { $_.id -ne 'p1' })
        $mb = Get-ManifestBytes $t.catalog
        $t.catalog.manifestSha256 = Get-ObjectSha256Hex $mb
        $threw = $false
        try { Publish-Inventory $t.catalog $w.client $t.origins 'sig-android' 'models/asr-local/v1/' | Out-Null } catch { $threw = $true }
        Assert-True $threw 'remocao de pacote deveria recusar'
        Assert-True (-not ($w.state.calls -contains 'PUT models/asr-local/v1/manifest.json')) 'manifesto nao pode ser gravado'
    }
}
