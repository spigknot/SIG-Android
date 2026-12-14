<#
.SYNOPSIS
    Publicador fechado do ASR local no Cloudflare R2 (bucket sig-android,
    prefixo models/asr-local/v1/). Modos: Plan (padrao, sem rede de escrita),
    VerifyLocal, Publish e VerifyRemote.

.DESCRIPTION
    O inventario autoritativo e app/src/main/assets/local_asr/catalog-v1.json
    (bytes + SHA-256 por arquivo, fixados no APK). VerifyLocal recalcula tudo
    em streaming a partir das origens e confere o SHA do manifesto gerado com
    o fixado no catalogo. Publish so roda com autorizacao explicita e
    credencial externa do bucket correto: allowlist fechada, sem delete,
    sem sobrescrita (criacao condicional), manifesto por ultimo, verificacao
    por GET integral em streaming pela base publica. Nenhum segredo e lido de
    BuildConfig/Gradle/APK nem impresso em log.
#>
[CmdletBinding()]
param(
    [ValidateSet('Plan', 'VerifyLocal', 'Publish', 'VerifyRemote')]
    [string]$Mode = 'Plan',
    [string]$Bucket = 'sig-android',
    [string]$Prefix = 'models/asr-local/v1/',
    [string]$PublicBase = 'https://pub-6476622beda24c82875cb84f11f660ea.r2.dev/models/asr-local/v1/',
    [string]$CredentialPath = 'release/r2_config.json',
    [string]$CatalogPath = 'app/src/main/assets/local_asr/catalog-v1.json',
    [string]$ReceiptPath = 'build/local-asr-publish-receipt.json',
    [string]$PythonExe = 'python',
    [object]$ClientOverride = $null
)

$script:ExpectedBucket = 'sig-android'
$script:ExpectedPrefix = 'models/asr-local/v1/'

function Get-FileSha256Streaming {
    param([Parameter(Mandatory=$true)][string]$Path)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    $stream = [System.IO.File]::OpenRead($Path)
    try {
        $buffer = New-Object byte[] (8 * 1MB)
        while (($read = $stream.Read($buffer, 0, $buffer.Length)) -gt 0) {
            $sha.TransformBlock($buffer, 0, $read, $null, 0) | Out-Null
        }
        $sha.TransformFinalBlock($buffer, 0, 0) | Out-Null
        return ([System.BitConverter]::ToString($sha.Hash) -replace '-', '').ToLowerInvariant()
    } finally {
        $stream.Dispose()
        $sha.Dispose()
    }
}

function ConvertTo-Utf8NoBomBytes {
    param([Parameter(Mandatory=$true)][string]$Text)
    return (New-Object System.Text.UTF8Encoding($false)).GetBytes($Text)
}

function Get-Catalog {
    param([Parameter(Mandatory=$true)][string]$Path)
    if (-not (Test-Path $Path)) { throw "Catalogo nao encontrado: $Path" }
    return (Get-Content -Raw -Encoding UTF8 $Path | ConvertFrom-Json)
}

# Origens locais (leitura; pesos nunca duplicados). Tokenizer e JNI extraidos
# dos artefatos verificados para E:/SIG2/SIG-ANDROID-ASR-LOCAL/t01/preparacao/.
function Get-OriginMap {
    param([Parameter(Mandatory=$true)][string]$RepoRoot)
    $prep = 'E:/SIG2/SIG-ANDROID-ASR-LOCAL/t01/preparacao'
    $map = @{
        'benchmark/bench_10s.wav' = 'E:/SIG2/SIG-WIN-ASR-TEMP/bench_10s.wav'
        'qualcomm/common/decoder.onnx' = 'E:/SIG2/R05/t01/models/qualcomm/parakeet_tdt-onnx-float/decoder_onnx/decoder.onnx'
        'qualcomm/common/decoder.data' = 'E:/SIG2/R05/t01/models/qualcomm/parakeet_tdt-onnx-float/decoder_onnx/decoder.data'
        'qualcomm/common/joint.onnx' = 'E:/SIG2/R05/t01/models/qualcomm/parakeet_tdt-onnx-float/joint_onnx/joint.onnx'
        'qualcomm/common/joint.data' = 'E:/SIG2/R05/t01/models/qualcomm/parakeet_tdt-onnx-float/joint_onnx/joint.data'
        'qualcomm/common/vocab.txt' = "$prep/tokenizer/vocab.txt"
        'qualcomm/common/especiais.txt' = "$prep/tokenizer/especiais.txt"
        'qualcomm/cpu/encoder.onnx' = 'E:/SIG2/R07/t01/out/f1/p/encoder.onnx'
        'qualcomm/cpu/encoder.data' = 'E:/SIG2/R07/t01/out/f1/p/encoder.data'
        'qualcomm/npu/sm8850-htp-v81/encoder_ctx.onnx' = 'E:/SIG2/R11/t01/out/b0/ctx/encoder_ctx.onnx'
        'qualcomm/npu/sm8850-htp-v81/encoder_ctx_qnn.bin' = 'E:/SIG2/R11/t01/out/b0/ctx/encoder_ctx_qnn.bin'
        'tagarela/int8/encoder.int8.onnx' = 'E:/SIG2/BENCH-PC/t01/models/parakeet-tagarela-int8/encoder.int8.onnx'
        'tagarela/int8/decoder.int8.onnx' = 'E:/SIG2/BENCH-PC/t01/models/parakeet-tagarela-int8/decoder.int8.onnx'
        'tagarela/int8/joiner.int8.onnx' = 'E:/SIG2/BENCH-PC/t01/models/parakeet-tagarela-int8/joiner.int8.onnx'
        'tagarela/int8/tokens.txt' = 'E:/SIG2/BENCH-PC/t01/models/parakeet-tagarela-int8/tokens.txt'
        # Parakeet PT-BR 30s: origens preservadas na pasta da rodada Android
        # (nao compartilhadas com a rodada Windows).
        'parakeet-ptbr-30s/int8/encoder-model.int8.onnx' = 'E:/SIG2/SIG-ANDROID-PARAKEET-PTBR-30S/t01/origem/encoder-model.int8.onnx'
        'parakeet-ptbr-30s/int8/decoder_joint-model.int8.onnx' = 'E:/SIG2/SIG-ANDROID-PARAKEET-PTBR-30S/t01/origem/decoder_joint-model.int8.onnx'
        'parakeet-ptbr-30s/int8/nemo128.onnx' = 'E:/SIG2/SIG-ANDROID-PARAKEET-PTBR-30S/t01/origem/nemo128.onnx'
        'parakeet-ptbr-30s/int8/vocab.txt' = 'E:/SIG2/SIG-ANDROID-PARAKEET-PTBR-30S/t01/origem/vocab.txt'
        'parakeet-ptbr-30s/int8/config.json' = 'E:/SIG2/SIG-ANDROID-PARAKEET-PTBR-30S/t01/origem/config.json'
        'nemotron/common/decoder.int8.onnx' = 'E:/SIG2/BENCH-PC/t01/models/nemotron-320ms-int8/decoder.int8.onnx'
        'nemotron/common/joiner.int8.onnx' = 'E:/SIG2/BENCH-PC/t01/models/nemotron-320ms-int8/joiner.int8.onnx'
        'nemotron/common/tokens.txt' = 'E:/SIG2/BENCH-PC/t01/models/nemotron-320ms-int8/tokens.txt'
        'nemotron/320ms/encoder.int8.onnx' = 'E:/SIG2/BENCH-PC/t01/models/nemotron-320ms-int8/encoder.int8.onnx'
        'nemotron/560ms/encoder.int8.onnx' = 'E:/SIG2/BENCH-PC/t01/models/nemotron-560ms-int8/encoder.int8.onnx'
        'nemotron/1120ms/encoder.int8.onnx' = 'E:/SIG2/BENCH-PC/t01/models/nemotron-1120ms-int8/encoder.int8.onnx'
        'runtime/sherpa-onnx/2.0.4/arm64-v8a/libsherpa-onnx-jni.so' = "$prep/runtime/arm64-v8a/libsherpa-onnx-jni.so"
        'runtime/sherpa-onnx/2.0.4/x86_64/libsherpa-onnx-jni.so' = "$prep/runtime/x86_64/libsherpa-onnx-jni.so"
    }
    foreach ($id in @('qualcomm', 'tagarela', 'parakeet-ptbr-30s', 'nemotron', 'sherpa-onnx', 'benchmark')) {
        $map["licenses/$id/NOTICE.txt"] = Join-Path $RepoRoot "docs/local-asr/notices/$id.txt"
    }
    return $map
}

function Test-InventoryShape {
    param([Parameter(Mandatory=$true)]$Catalog)
    $seen = @{}
    foreach ($f in $Catalog.files) {
        $key = [string]$f.key
        if ($key -match '(^/|\\|\.\.|\?|^[A-Za-z]:)') { throw "Chave invalida no inventario: $key" }
        if ($seen.ContainsKey($key)) { throw "Chave duplicada no inventario: $key" }
        $seen[$key] = $true
        if ([string]::IsNullOrWhiteSpace([string]$f.role)) { throw "Papel faltante: $key" }
        if ([long]$f.bytes -lt 0) { throw "Bytes invalidos: $key" }
        if ([string]$f.sha256 -notmatch '^[0-9a-f]{64}$') { throw "SHA-256 invalido: $key" }
    }
    return $true
}

function Get-ManifestBytes {
    # Serializacao deterministica identica a do catalogo (python json indent=2,
    # ensure_ascii=False, LF final, UTF-8 sem BOM), sem o campo manifestSha256.
    param([Parameter(Mandatory=$true)]$Catalog, [string]$Python = 'python')
    $tmpIn = Join-Path $env:TEMP ("asr-catalog-" + [guid]::NewGuid().ToString('N') + ".json")
    $tmpPy = Join-Path $env:TEMP ("asr-manifest-" + [guid]::NewGuid().ToString('N') + ".py")
    try {
        $Catalog | ConvertTo-Json -Depth 10 | Set-Content -Encoding UTF8 $tmpIn
        @'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8-sig"))
d.pop("manifestSha256", None)
sys.stdout.buffer.write((json.dumps(d, indent=2, ensure_ascii=False) + "\n").encode("utf-8"))
'@ | Set-Content -Encoding UTF8 $tmpPy
        $out = & $Python $tmpPy $tmpIn
        if ($LASTEXITCODE -ne 0) { throw "Falha ao serializar o manifesto" }
        # stdout capturado pelo PowerShell pode vir como linhas; reconstruir via arquivo.
        $tmpOut = Join-Path $env:TEMP ("asr-manifest-out-" + [guid]::NewGuid().ToString('N') + ".json")
        @'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8-sig"))
d.pop("manifestSha256", None)
open(sys.argv[2], "wb").write((json.dumps(d, indent=2, ensure_ascii=False) + "\n").encode("utf-8"))
'@ | Set-Content -Encoding UTF8 $tmpPy
        & $Python $tmpPy $tmpIn $tmpOut
        if ($LASTEXITCODE -ne 0) { throw "Falha ao serializar o manifesto" }
        $bytes = [System.IO.File]::ReadAllBytes($tmpOut)
        Remove-Item $tmpOut -Force -ErrorAction SilentlyContinue
        return $bytes
    } finally {
        Remove-Item $tmpIn, $tmpPy -Force -ErrorAction SilentlyContinue
    }
}

function Get-ObjectSha256Hex {
    param([byte[]]$Bytes)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try { return ([System.BitConverter]::ToString($sha.ComputeHash($Bytes)) -replace '-', '').ToLowerInvariant() }
    finally { $sha.Dispose() }
}

function Show-Plan {
    param([Parameter(Mandatory=$true)]$Catalog, [Parameter(Mandatory=$true)][string]$Bucket, [Parameter(Mandatory=$true)][string]$Prefix)
    Test-InventoryShape $Catalog | Out-Null
    $unique = @{}
    [long]$total = 0
    foreach ($f in $Catalog.files) {
        $total += [long]$f.bytes
        $unique[[string]$f.sha256] = $true
        Write-Output ("PLAN {0} bytes={1} sha256={2}" -f $f.key, $f.bytes, ([string]$f.sha256).Substring(0, 12))
    }
    foreach ($p in $Catalog.packages) {
        Write-Output ("PACKAGE {0} backend={1} files={2} requires={3}" -f $p.id, $p.backend, $p.fileIds.Count, ($p.requires -join ','))
    }
    Write-Output ("DESTINO bucket={0} prefixo={1} arquivos={2} bytes_por_chave={3} conteudos_unicos={4}" -f $Bucket, $Prefix, $Catalog.files.Count, $total, $unique.Count)
    Write-Output ("BENCHMARK id={0} bytes={1} sha256={2}" -f $Catalog.benchmark.id, $Catalog.benchmark.bytes, $Catalog.benchmark.sha256)
}

function Invoke-VerifyLocal {
    param(
        [Parameter(Mandatory=$true)]$Catalog,
         [Parameter(Mandatory=$true)][hashtable]$OriginMap,
         [string]$Python = 'python'
    )
    Test-InventoryShape $Catalog | Out-Null
    $uniqueBySha = @{}
    [long]$uniqueBytes = 0
    foreach ($f in $Catalog.files) {
        $key = [string]$f.key
        if (-not $OriginMap.ContainsKey($key)) { throw "Origem nao mapeada: $key" }
        $origin = $OriginMap[$key]
        if (-not (Test-Path $origin)) { throw "Origem ausente: $key ($origin)" }
        $actualBytes = (Get-Item $origin).Length
        if ($actualBytes -ne [long]$f.bytes) { throw "Bytes divergem: $key esperado=$($f.bytes) real=$actualBytes" }
        $actualSha = Get-FileSha256Streaming $origin
        if ($actualSha -ne [string]$f.sha256) { throw "SHA-256 diverge: $key" }
        if (-not $uniqueBySha.ContainsKey($actualSha)) {
            $uniqueBySha[$actualSha] = $true
            $uniqueBytes += $actualBytes
        }
        Write-Output ("OK {0} bytes={1}" -f $key, $actualBytes)
    }
    $manifestBytes = Get-ManifestBytes $Catalog -Python $Python
    $manifestSha = Get-ObjectSha256Hex $manifestBytes
    if ($manifestSha -ne [string]$Catalog.manifestSha256) {
        throw "SHA do manifesto gerado diverge do catalogo: $manifestSha"
    }
    Write-Output ("VERIFYLOCAL_OK arquivos={0} bytes_unicos={1} manifesto_sha256={2}" -f $Catalog.files.Count, $uniqueBytes, $manifestSha)
}

function Test-CredentialFile {
    param([Parameter(Mandatory=$true)][string]$Path, [Parameter(Mandatory=$true)][string]$Bucket)
    if (-not (Test-Path $Path)) { throw "Credencial R2 ausente ($Path): Publish/VerifyRemote BLOQUEADO ate a coordenacao liberar" }
    $cfg = Get-Content -Raw $Path | ConvertFrom-Json
    if ([string]$cfg.bucket -ne $Bucket) { throw "Credencial para bucket incorreto" }
    if ([string]::IsNullOrWhiteSpace([string]$cfg.endpoint) -or
        [string]::IsNullOrWhiteSpace([string]$cfg.access_key_id) -or
        [string]::IsNullOrWhiteSpace([string]$cfg.secret_access_key)) {
        throw "Credencial R2 incompleta"
    }
    return $cfg
}

function Test-AdditiveManifest {
    # Atualizacao controlada do manifesto: o catalogo novo precisa ser um
    # SUPERCONJUNTO estrito do remoto. Payload/pacote/atribuicao/benchmark
    # existente que suma ou mude de bytes/SHA recusa a atualizacao. So o
    # manifesto pode ser substituido; objetos de payload continuam imutaveis.
    param(
        [Parameter(Mandatory=$true)]$Remote,
        [Parameter(Mandatory=$true)]$Catalog
    )
    if ($null -eq $Remote) { throw 'Manifesto remoto ilegivel para atualizacao aditiva' }
    $newFiles = @{}
    foreach ($f in $Catalog.files) { $newFiles[[string]$f.key] = $f }
    if ($null -ne $Remote.files) {
        foreach ($rf in $Remote.files) {
            $key = [string]$rf.key
            if (-not $newFiles.ContainsKey($key)) {
                throw "Atualizacao nao aditiva: payload removido do manifesto: $key"
            }
            $nf = $newFiles[$key]
            if ([long]$nf.bytes -ne [long]$rf.bytes -or [string]$nf.sha256 -ne [string]$rf.sha256) {
                throw "Atualizacao nao aditiva: payload alterado no manifesto: $key"
            }
        }
    }
    $newPackages = @{}
    foreach ($p in $Catalog.packages) { $newPackages[[string]$p.id] = $p }
    if ($null -ne $Remote.packages) {
        foreach ($rp in $Remote.packages) {
            $id = [string]$rp.id
            if (-not $newPackages.ContainsKey($id)) {
                throw "Atualizacao nao aditiva: pacote removido do manifesto: $id"
            }
            $np = $newPackages[$id]
            $oldIds = @($rp.fileIds | ForEach-Object { [string]$_ }) -join '|'
            $newIds = @($np.fileIds | ForEach-Object { [string]$_ }) -join '|'
            $oldReq = @($rp.requires | ForEach-Object { [string]$_ }) -join '|'
            $newReq = @($np.requires | ForEach-Object { [string]$_ }) -join '|'
            if ([string]$rp.backend -ne [string]$np.backend -or $oldIds -ne $newIds -or $oldReq -ne $newReq) {
                throw "Atualizacao nao aditiva: pacote alterado no manifesto: $id"
            }
        }
    }
    $newAttributions = @{}
    foreach ($a in $Catalog.attributions) { $newAttributions[[string]$a.id] = $a }
    if ($null -ne $Remote.attributions) {
        foreach ($ra in $Remote.attributions) {
            $id = [string]$ra.id
            if (-not $newAttributions.ContainsKey($id)) {
                throw "Atualizacao nao aditiva: atribuicao removida do manifesto: $id"
            }
            $na = $newAttributions[$id]
            if ([string]$ra.license -ne [string]$na.license -or
                [string]$ra.noticeKey -ne [string]$na.noticeKey) {
                throw "Atualizacao nao aditiva: atribuicao alterada no manifesto: $id"
            }
        }
    }
    if ($null -ne $Remote.benchmark) {
        $nb = $Catalog.benchmark
        if ($null -eq $nb -or [string]$Remote.benchmark.id -ne [string]$nb.id -or
            [string]$Remote.benchmark.key -ne [string]$nb.key -or
            [long]$Remote.benchmark.bytes -ne [long]$nb.bytes -or
            [string]$Remote.benchmark.sha256 -ne [string]$nb.sha256) {
            throw 'Atualizacao nao aditiva: benchmark alterado no manifesto'
        }
    }
    return $true
}

function Publish-Inventory {
    # Cliente injetavel: hashtable com scriptblocks Head/GetSha256/PutIfAbsent/
    # GetPublicSha256/TestRange/AbortOwnMultipart. Nenhuma operacao de delete.
    param(
        [Parameter(Mandatory=$true)]$Catalog,
         [Parameter(Mandatory=$true)][hashtable]$Client,
         [Parameter(Mandatory=$true)][hashtable]$OriginMap,
         [Parameter(Mandatory=$true)][string]$Bucket,
         [Parameter(Mandatory=$true)][string]$Prefix,
         [string]$Python = 'python'
    )
    if ($Bucket -ne $script:ExpectedBucket) { throw "Bucket incorreto: $Bucket (esperado $script:ExpectedBucket)" }
    if ($Prefix -ne $script:ExpectedPrefix) { throw "Prefixo incorreto: $Prefix (esperado $script:ExpectedPrefix)" }
    Test-InventoryShape $Catalog | Out-Null
    $manifestBytes = Get-ManifestBytes $Catalog -Python $Python
    $manifestSha = Get-ObjectSha256Hex $manifestBytes
    if ($manifestSha -ne [string]$Catalog.manifestSha256) { throw "Manifesto nao confere com o catalogo fixado no app" }

    $published = @()
    $skipped = @()
    foreach ($f in $Catalog.files) {
        $key = [string]$f.key
        $fullKey = $Prefix + $key
        $head = & $Client.Head $fullKey
        if ($head.exists) {
            if ([long]$head.bytes -ne [long]$f.bytes) { throw "Colisao/truncado no R2: $key" }
            $remoteSha = & $Client.GetSha256 $fullKey
            if ($remoteSha -ne [string]$f.sha256) { throw "Colisao (SHA divergente) no R2: $key" }
            $skipped += $key
            continue
        }
        $origin = $OriginMap[$key]
        if (-not (Test-Path $origin)) { throw "Origem ausente: $key" }
        $created = $false
        $multipartId = $null
        try {
            $created = & $Client.PutIfAbsent $fullKey $origin
            if (-not $created) { throw "Criacao condicional recusou (objeto surgiu): $key" }
            # Integridade no momento do PUT via leitura autenticada do bucket.
            # A prova publica integral (GET publico + Range) e o VerifyRemote,
            # etapa separada: o dominio publico pode levar minutos para propagar
            # um objeto recem-criado (403/404 transitorios observados no R2).
            $storedSha = & $Client.GetSha256 $fullKey
            if ($storedSha -ne [string]$f.sha256) { throw "SHA no bucket diverge apos PUT: $key" }
        } catch {
            if ($Client.ContainsKey('AbortOwnMultipart')) { & $Client.AbortOwnMultipart $fullKey | Out-Null }
            throw
        }
        $published += $key
    }

    # Manifesto por ultimo. Ausente: criacao condicional. Presente com outro
    # SHA: atualizacao aditiva controlada (nunca remove/altera payload,
    # pacote, atribuicao ou benchmark ja publicado); so o manifesto e mutavel.
    $manifestKey = $Prefix + 'manifest.json'
    $manifestAction = 'reused'
    $mHead = & $Client.Head $manifestKey
    if ($mHead.exists) {
        $remoteSha = & $Client.GetSha256 $manifestKey
        if ($remoteSha -ne $manifestSha) {
            $remoteManifest = & $Client.GetJson $manifestKey
            Test-AdditiveManifest $remoteManifest $Catalog | Out-Null
            $tmpManifest = Join-Path $env:TEMP ("asr-manifest-pub-" + [guid]::NewGuid().ToString('N') + ".json")
            try {
                [System.IO.File]::WriteAllBytes($tmpManifest, $manifestBytes)
                $updated = & $Client.PutManifest $manifestKey $tmpManifest
                if (-not $updated) { throw "Atualizacao condicional do manifesto recusada (concorrencia)" }
            } finally { Remove-Item $tmpManifest -Force -ErrorAction SilentlyContinue }
            $storedSha = & $Client.GetSha256 $manifestKey
            if ($storedSha -ne $manifestSha) { throw "SHA no bucket do manifesto diverge" }
            $manifestAction = 'updated-additive'
        }
    } else {
        $tmpManifest = Join-Path $env:TEMP ("asr-manifest-pub-" + [guid]::NewGuid().ToString('N') + ".json")
        try {
            [System.IO.File]::WriteAllBytes($tmpManifest, $manifestBytes)
            $created = & $Client.PutIfAbsent $manifestKey $tmpManifest
            if (-not $created) { throw "Criacao condicional recusou o manifesto" }
        } finally { Remove-Item $tmpManifest -Force -ErrorAction SilentlyContinue }
        $storedSha = & $Client.GetSha256 $manifestKey
        if ($storedSha -ne $manifestSha) { throw "SHA no bucket do manifesto diverge" }
        $manifestAction = 'created'
    }
    return @{ published = $published; skipped = $skipped; manifestSha256 = $manifestSha; manifestAction = $manifestAction }
}

function Invoke-VerifyRemote {
    param([Parameter(Mandatory=$true)]$Catalog, [Parameter(Mandatory=$true)][hashtable]$Client,
          [Parameter(Mandatory=$true)][string]$Bucket, [Parameter(Mandatory=$true)][string]$Prefix, [string]$Python = 'python')
    if ($Bucket -ne $script:ExpectedBucket) { throw "Bucket incorreto" }
    if ($Prefix -ne $script:ExpectedPrefix) { throw "Prefixo incorreto" }
    $manifestBytes = Get-ManifestBytes $Catalog -Python $Python
    $manifestSha = Get-ObjectSha256Hex $manifestBytes
    foreach ($f in $Catalog.files) {
        $publicSha = & $Client.GetPublicSha256 ($Prefix + [string]$f.key)
        if ($publicSha -ne [string]$f.sha256) { throw "GET publico diverge: $($f.key)" }
    }
    if ('qualcomm/cpu/encoder.data' -in @($Catalog.files | ForEach-Object { [string]$_.key })) {
        if (-not (& $Client.TestRange ($Prefix + 'qualcomm/cpu/encoder.data'))) { throw "Range nao atendido no encoder.data" }
    }
    $remoteManifestSha = & $Client.GetPublicSha256 ($Prefix + 'manifest.json')
    if ($remoteManifestSha -ne $manifestSha) { throw "Manifesto remoto diverge do catalogo" }
    Write-Output "VERIFYREMOTE_OK"
}

function New-Boto3Client {
    # Cliente S3-compativel (R2) via boto3 do host; credenciais so via stdin.
    param([Parameter(Mandatory=$true)]$Config, [Parameter(Mandatory=$true)][string]$PublicBase,
          [Parameter(Mandatory=$true)][string]$Prefix, [string]$Python = 'python')
    $helper = Join-Path $env:TEMP ("asr-r2-helper-" + [guid]::NewGuid().ToString('N') + ".py")
    @'
import boto3, hashlib, json, sys, urllib.request
from botocore.exceptions import ClientError
req = json.load(sys.stdin)
s3 = boto3.client("s3", endpoint_url=req["endpoint"], aws_access_key_id=req["ak"],
                  aws_secret_access_key=req["sk"], region_name="auto")
op = req["op"]; bucket = req["bucket"]; key = req.get("key")
def out(x): sys.stdout.write(json.dumps(x))
if op == "head":
    try:
        r = s3.head_object(Bucket=bucket, Key=key)
        out({"exists": True, "bytes": r["ContentLength"]})
    except ClientError as e:
        if e.response["Error"]["Code"] in ("404", "NoSuchKey", "NotFound"):
            out({"exists": False})
        else: raise
elif op == "get_sha256":
    h = hashlib.sha256()
    body = s3.get_object(Bucket=bucket, Key=key)["Body"]
    while True:
        chunk = body.read(8 * 1024 * 1024)
        if not chunk: break
        h.update(chunk)
    out({"sha256": h.hexdigest()})
elif op == "get_json":
    body = s3.get_object(Bucket=bucket, Key=key)["Body"].read()
    out({"json": json.loads(body.decode("utf-8"))})
elif op == "put_manifest":
    if not key.endswith("/manifest.json"):
        raise RuntimeError("put_manifest so pode gravar manifest.json")
    path = req["path"]
    head = s3.head_object(Bucket=bucket, Key=key)
    etag = head.get("ETag")
    kwargs = {"IfMatch": etag} if etag else {}
    try:
        s3.put_object(Bucket=bucket, Key=key, Body=open(path, "rb"), **kwargs)
        out({"created": True, "conditional": bool(etag)})
    except ClientError as e:
        code = e.response["Error"]["Code"]
        if code in ("PreconditionFailed", "412"):
            out({"created": False})
        else:
            raise
elif op == "put_if_absent":
    path = req["path"]
    try:
        s3.put_object(Bucket=bucket, Key=key, Body=open(path, "rb"), IfNoneMatch="*")
        out({"created": True})
    except ClientError as e:
        code = e.response["Error"]["Code"]
        if code in ("PreconditionFailed", "412"):
            out({"created": False})
        elif code in ("InvalidArgument", "NotImplemented"):
            raise RuntimeError("criacao condicional indisponivel")
        else:
            # Multipart com rechecagem de ausencia antes do complete; aborta o proprio em falha.
            mp = s3.create_multipart_upload(Bucket=bucket, Key=key)
            parts = []
            try:
                import os
                size = os.path.getsize(path); n = 0
                with open(path, "rb") as fh:
                    while True:
                        data = fh.read(64 * 1024 * 1024)
                        if not data: break
                        n += 1
                        pr = s3.upload_part(Bucket=bucket, Key=key, UploadId=mp["UploadId"],
                                            PartNumber=n, Body=data)
                        parts.append({"ETag": pr["ETag"], "PartNumber": n})
                try:
                    s3.head_object(Bucket=bucket, Key=key)
                    raise RuntimeError("objeto surgiu durante multipart")
                except ClientError:
                    pass
                s3.complete_multipart_upload(Bucket=bucket, Key=key, UploadId=mp["UploadId"],
                                             MultipartUpload={"Parts": parts})
                out({"created": True})
            except Exception:
                try: s3.abort_multipart_upload(Bucket=bucket, Key=key, UploadId=mp["UploadId"])
                except Exception: pass
                raise
elif op == "get_public_sha256":
    h = hashlib.sha256()
    with urllib.request.urlopen(urllib.request.Request(req["url"], headers={"User-Agent": "SIG-Android-Publisher/1.0 (+https://github.com/spigknot/SIG-Android)"})) as resp:
        while True:
            chunk = resp.read(8 * 1024 * 1024)
            if not chunk: break
            h.update(chunk)
    out({"sha256": h.hexdigest()})
elif op == "test_range":
    r = urllib.request.Request(req["url"], headers={"Range": "bytes=0-1023", "User-Agent": "SIG-Android-Publisher/1.0 (+https://github.com/spigknot/SIG-Android)"})
    with urllib.request.urlopen(r) as resp:
        data = resp.read()
        out({"ok": resp.status == 206 and len(data) == 1024})
else:
    raise RuntimeError("op desconhecida: " + op)
'@ | Set-Content -Encoding UTF8 $helper

    $makeReq = {
        param($op, $key, $extra)
        $req = @{ op = $op; endpoint = [string]$Config.endpoint; ak = [string]$Config.access_key_id;
                  sk = [string]$Config.secret_access_key; bucket = [string]$Config.bucket; key = $key }
        if ($extra) { foreach ($k in $extra.Keys) { $req[$k] = $extra[$k] } }
        $json = $req | ConvertTo-Json -Compress
        $result = $json | & $Python $helper 2>&1
        if ($LASTEXITCODE -ne 0) { throw "R2 op $op falhou: $result" }
        return ($result | Select-Object -Last 1 | ConvertFrom-Json)
    }.GetNewClosure()
    $suffix = { param($fullKey) $fullKey.Substring($Prefix.Length) }.GetNewClosure()
    return @{
        Head = { param($key) & $makeReq 'head' $key $null }.GetNewClosure()
        GetSha256 = { param($key) (& $makeReq 'get_sha256' $key $null).sha256 }.GetNewClosure()
        GetJson = { param($key) (& $makeReq 'get_json' $key $null).json }.GetNewClosure()
        PutManifest = {
            param($key, $path)
            if ($key -ne ($Prefix + 'manifest.json')) { throw "PutManifest recusado fora do manifesto: $key" }
            (& $makeReq 'put_manifest' $key @{ path = $path }).created
        }.GetNewClosure()
        PutIfAbsent = { param($key, $path) (& $makeReq 'put_if_absent' $key @{ path = $path }).created }.GetNewClosure()
        GetPublicSha256 = {
            param($key)
            $url = $PublicBase + (& $suffix $key)
            $last = $null
            for ($i = 0; $i -lt 60; $i++) {
                try { return (& $makeReq 'get_public_sha256' $key @{ url = $url }).sha256 }
                catch {
                    $last = $_
                    if ($_.Exception.Message -notmatch '403|404|Forbidden|Not Found') { throw }
                    if ($i -lt 59) { Start-Sleep -Seconds 5 }
                }
            }
            throw $last
        }.GetNewClosure()
        TestRange = {
            param($key)
            $url = $PublicBase + (& $suffix $key)
            $last = $null
            for ($i = 0; $i -lt 60; $i++) {
                try { return (& $makeReq 'test_range' $key @{ url = $url }).ok }
                catch {
                    $last = $_
                    if ($_.Exception.Message -notmatch '403|404|Forbidden|Not Found') { throw }
                    if ($i -lt 59) { Start-Sleep -Seconds 5 }
                }
            }
            throw $last
        }.GetNewClosure()
        AbortOwnMultipart = { param($key) $null }
    }
}

if ($MyInvocation.InvocationName -ne '.') {
    $repoRoot = (Get-Location).Path
    $catalog = Get-Catalog $CatalogPath
    switch ($Mode) {
        'Plan' {
            Show-Plan $catalog $Bucket $Prefix
        }
        'VerifyLocal' {
            Invoke-VerifyLocal $catalog (Get-OriginMap $repoRoot) -Python $PythonExe
        }
        'Publish' {
            if ($null -ne $ClientOverride) {
                $result = Publish-Inventory $catalog $ClientOverride (Get-OriginMap $repoRoot) $Bucket $Prefix -Python $PythonExe
            } else {
                $cfg = Test-CredentialFile $CredentialPath $Bucket
                $realClient = New-Boto3Client $cfg $PublicBase $Prefix -Python $PythonExe
                $result = Publish-Inventory $catalog $realClient (Get-OriginMap $repoRoot) $Bucket $Prefix -Python $PythonExe
            }
            $receiptDir = Split-Path $ReceiptPath -Parent
            if ($receiptDir) { New-Item -ItemType Directory -Force $receiptDir | Out-Null }
            @{ bucket = $Bucket; prefix = $Prefix; manifestSha256 = $result.manifestSha256;
               manifestAction = $result.manifestAction;
               published = $result.published; skipped = $result.skipped } |
              ConvertTo-Json -Depth 5 | Set-Content -Encoding UTF8 $ReceiptPath
            Write-Output "PUBLISH_OK manifesto_sha256=$($result.manifestSha256)"
        }
        'VerifyRemote' {
            if ($null -ne $ClientOverride) {
                Invoke-VerifyRemote $catalog $ClientOverride $Bucket $Prefix -Python $PythonExe
            } else {
                $cfg = Test-CredentialFile $CredentialPath $Bucket
                $realClient = New-Boto3Client $cfg $PublicBase $Prefix -Python $PythonExe
                Invoke-VerifyRemote $catalog $realClient $Bucket $Prefix -Python $PythonExe
            }
        }
    }
}
