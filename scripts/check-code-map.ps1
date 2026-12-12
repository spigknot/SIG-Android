# Roteador de código: valida a tabela "Rotas por tarefa" do MODULE-MAP.md e o
# bloco canônico curado. Check é somente leitura. -Sync reescreve SÓ o bloco
# existente no AGENTS.md (par único de marcadores em linha própria), preservando
# byte a byte tudo o que vem antes e depois, inclusive BOM e EOL mistos.
param(
    [string]$RepositoryRoot = "",
    [switch]$Quiet,
    [switch]$Json,
    [switch]$Sync
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

if ([string]::IsNullOrWhiteSpace($RepositoryRoot)) {
    $RepositoryRoot = Split-Path -Parent $PSScriptRoot
}

$root = (Resolve-Path -LiteralPath $RepositoryRoot).Path
$mapPath = Join-Path $root "MODULE-MAP.md"
$agentsPath = Join-Path $root "AGENTS.md"
$routesHeading = "Rotas por tarefa"
$beginMarker = "<!-- code-map:begin -->"
$endMarker = "<!-- code-map:end -->"
$blockLimit = 900
$preview = 10
$utf8 = New-Object System.Text.UTF8Encoding($false)

# ---------- documento ----------

function Read-Doc {
    param([string]$Path)
    $bytes = [IO.File]::ReadAllBytes($Path)
    $hasBom = ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)
    $offset = if ($hasBom) { 3 } else { 0 }
    return [pscustomobject]@{
        HasBom = $hasBom
        Text   = $utf8.GetString($bytes, $offset, $bytes.Length - $offset)
    }
}

function Write-Doc {
    param([string]$Path, [string]$Text, [bool]$HasBom)
    if ($HasBom) {
        [IO.File]::WriteAllBytes($Path, ([byte[]](0xEF, 0xBB, 0xBF) + $utf8.GetBytes($Text)))
    } else {
        [IO.File]::WriteAllBytes($Path, $utf8.GetBytes($Text))
    }
}

# Linhas com deslocamento real no texto (EOL CRLF, LF ou misto preservados).
function Get-LineSpans {
    param([string]$Text)
    $spans = New-Object System.Collections.Generic.List[object]
    $i = 0
    while ($i -lt $Text.Length) {
        $nl = $Text.IndexOf("`n", $i)
        if ($nl -lt 0) {
            $spans.Add([pscustomobject]@{ Start = $i; Length = $Text.Length - $i }) | Out-Null
            break
        }
        $length = $nl - $i
        if ($length -gt 0 -and $Text[$nl - 1] -eq "`r") { $length-- }
        $spans.Add([pscustomobject]@{ Start = $i; Length = $length }) | Out-Null
        $i = $nl + 1
    }
    return $spans
}

# Bloco = par ÚNICO de linhas exatamente iguais aos marcadores. Marcador no meio
# de uma linha (ou par duplicado/incompleto/fora de ordem) é erro, nunca palpite.
function Get-BlockState {
    param([string]$Text)
    $spans = @(Get-LineSpans -Text $Text)
    $beginLines = New-Object System.Collections.Generic.List[object]
    $endLines = New-Object System.Collections.Generic.List[object]
    foreach ($span in $spans) {
        $content = $Text.Substring($span.Start, $span.Length).Trim()
        if ($content -ceq $beginMarker) { $beginLines.Add($span) | Out-Null }
        elseif ($content -ceq $endMarker) { $endLines.Add($span) | Out-Null }
    }
    $rawBegin = ([regex]::Matches($Text, [regex]::Escape($beginMarker))).Count
    $rawEnd = ([regex]::Matches($Text, [regex]::Escape($endMarker))).Count
    $embedded = ($rawBegin -ne $beginLines.Count) -or ($rawEnd -ne $endLines.Count)
    if ($embedded) {
        return [pscustomobject]@{ State = "embedded"; Text = ""; Start = -1; End = -1 }
    }
    if ($rawBegin -eq 0 -and $rawEnd -eq 0) {
        return [pscustomobject]@{ State = "absent"; Text = ""; Start = -1; End = -1 }
    }
    if ($beginLines.Count -ne 1 -or $endLines.Count -ne 1) {
        return [pscustomobject]@{ State = "duplicated"; Text = ""; Start = -1; End = -1 }
    }
    $start = $beginLines[0].Start
    $end = $endLines[0].Start + $endLines[0].Length
    if ($end -le $start) {
        return [pscustomobject]@{ State = "duplicated"; Text = ""; Start = -1; End = -1 }
    }
    return [pscustomobject]@{ State = "ok"; Text = $Text.Substring($start, $end - $start); Start = $start; End = $end }
}

function ConvertTo-Slug {
    param([string]$Heading)
    $slug = $Heading.ToLowerInvariant()
    $slug = [regex]::Replace($slug, '[^\p{L}\p{N}\s_-]', '')
    $slug = [regex]::Replace($slug, '[\s_]+', '-')
    $slug = [regex]::Replace($slug, '-+', '-')
    return $slug.Trim('-')
}

function Get-BlockInner {
    param([string]$Block)
    $lines = @($Block -split "`r?`n")
    if ($lines.Count -lt 2) { return "" }
    return (($lines[1..($lines.Count - 2)]) -join "`n").Trim()
}

function Test-BlockCuration {
    param([string]$Block)
    $problems = New-Object System.Collections.Generic.List[string]
    $inner = Get-BlockInner -Block $Block
    if ($inner.Length -gt $blockLimit) { $problems.Add(("conteúdo entre marcadores com {0} caracteres (teto {1})" -f $inner.Length, $blockLimit)) | Out-Null }
    if ($Block -notmatch [regex]::Escape("MODULE-MAP.md#rotas-por-tarefa")) { $problems.Add("bloco sem link relativo para MODULE-MAP.md#rotas-por-tarefa") | Out-Null }
    if ($Block -notmatch 'check-code-map\.ps1') { $problems.Add("bloco sem o comando de manutenção (check-code-map.ps1)") | Out-Null }
    if ($Block -match '\d{4}-\d{2}-\d{2}' -or $Block -match '\d{2}/\d{2}/\d{4}') { $problems.Add("bloco com data (curadoria exige conteúdo estável)") | Out-Null }
    if ($Block -match '\b[0-9a-fA-F]{40}\b') { $problems.Add("bloco com hash (curadoria exige conteúdo estável)") | Out-Null }
    # "primeiras ~40 linhas" é instrução de leitura, não métrica do repositório.
    $metrics = [regex]::Replace($Block, '(?i)(primeiras?|at[ée])\s*~?\d+(?:\s*[–-]\s*\d+)?|~\d+', '')
    if ($metrics -match '(?i)\b\d+\s+(fontes|linhas|arquivos|testes|rotas)\b') { $problems.Add("bloco com contagem volátil") | Out-Null }
    return @($problems)
}

function Test-LinkTarget {
    param([string]$Target, [string]$MapRelative)
    $problems = New-Object System.Collections.Generic.List[string]
    if ($Target -match '^[A-Za-z][A-Za-z0-9+.-]*:') { $problems.Add("link com esquema/absoluto: $Target") | Out-Null; return @($problems) }
    if ($Target.StartsWith("/") -or $Target.StartsWith("\")) { $problems.Add("link absoluto: $Target") | Out-Null; return @($problems) }
    if ($Target.Contains("\")) { $problems.Add("link com separador Windows: $Target") | Out-Null; return @($problems) }
    if ($Target.Contains("%")) { $problems.Add("link com escape percentual: $Target") | Out-Null; return @($problems) }
    $path = $Target
    $anchor = ""
    $hashIndex = $Target.IndexOf("#")
    if ($hashIndex -ge 0) {
        $path = $Target.Substring(0, $hashIndex)
        $anchor = $Target.Substring($hashIndex + 1)
    }
    if ([string]::IsNullOrWhiteSpace($path)) { $path = $MapRelative }
    $segments = @($path -split '/' | Where-Object { $_ -ne "" })
    if ($segments.Count -eq 0) { $problems.Add("link sem destino: $Target") | Out-Null; return @($problems) }
    foreach ($segment in $segments) {
        if ($segment -eq "." -or $segment -eq "..") {
            $problems.Add("link com traversal: $Target") | Out-Null
            return @($problems)
        }
    }
    $full = Join-Path $root ($segments -join [IO.Path]::DirectorySeparatorChar)
    $resolvedRoot = [IO.Path]::GetFullPath($root).TrimEnd([IO.Path]::DirectorySeparatorChar)
    $resolvedFull = [IO.Path]::GetFullPath($full)
    if (-not $resolvedFull.StartsWith($resolvedRoot + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) {
        $problems.Add("link fora do repositório: $Target") | Out-Null
        return @($problems)
    }
    if (-not (Test-Path -LiteralPath $resolvedFull -PathType Leaf)) {
        $problems.Add("destino inexistente: $Target") | Out-Null
        return @($problems)
    }
    if (-not [string]::IsNullOrWhiteSpace($anchor) -and $resolvedFull -notmatch '\.md$') {
        # Âncora só é verificável em Markdown; ignorar em alvo de código esconderia link morto.
        $problems.Add("âncora não verificável em alvo não-Markdown: $Target") | Out-Null
        return @($problems)
    }
    if (-not [string]::IsNullOrWhiteSpace($anchor) -and $resolvedFull -match '\.md$') {
        $doc = (Read-Doc -Path $resolvedFull).Text
        $wanted = ConvertTo-Slug -Heading $anchor
        $found = $false
        foreach ($span in @(Get-LineSpans -Text $doc)) {
            $line = $doc.Substring($span.Start, $span.Length)
            if ($line -notmatch '^#{1,6}\s+') { continue }
            if ((ConvertTo-Slug -Heading ($line -replace '^#{1,6}\s+', '')) -eq $wanted) { $found = $true; break }
        }
        if (-not $found) { $problems.Add("âncora inexistente: $Target") | Out-Null }
    }
    return @($problems)
}

function Split-Row {
    param([string]$Row)
    return @($Row.Trim().Trim("|") -split '\s*\|\s*')
}

# ---------- resultado ----------

$script:failures = New-Object System.Collections.Generic.List[string]
$script:routeIds = New-Object System.Collections.Generic.List[string]
$script:mirror = "unknown"
$script:blockLength = 0
$script:synced = $false

function Complete-Run {
    param([string]$Note = "")
    $status = if ($script:failures.Count -eq 0) { "pass" } else { "fail" }
    $result = [ordered]@{
        contract    = "sig-code-map/v1"
        status      = $status
        exitCode    = if ($status -eq "pass") { 0 } else { 2 }
        routeCount  = $script:routeIds.Count
        routeIds    = @($script:routeIds)
        agentMirror = $script:mirror
        blockLength = $script:blockLength
        synced      = [bool]$script:synced
        comparison  = "routes+block-vs-code"
    }
    if ($Note) { $result["note"] = $Note }
    if ($script:failures.Count -gt 0) {
        $result["diagnostics"] = @($script:failures)
        $result["diagnostic"] = $script:failures[0]
    }
    if ($Json) {
        $result | ConvertTo-Json -Depth 5 -Compress
    } elseif ($status -eq "pass") {
        if (-not $Quiet) {
            if ($script:synced) { Write-Output ("SYNC: bloco espelhado no AGENTS.md ({0} rotas)" -f $script:routeIds.Count) }
            elseif ($Quiet -eq $false) { Write-Output ("PASS: {0} rota(s) com link real e bloco espelhado" -f $script:routeIds.Count) }
        }
    } else {
        if (-not $Quiet) {
            foreach ($failure in $script:failures) { [Console]::Error.WriteLine(("commit bloqueado: {0}" -f $failure)) }
        }
    }
    exit $result["exitCode"]
}

function Add-Failure {
    param([string]$Diagnostic)
    $script:failures.Add($Diagnostic) | Out-Null
}

# ---------- 1. mapa presente ----------

if (-not (Test-Path -LiteralPath $mapPath -PathType Leaf)) {
    # Repositório sem fontes de produção (fixture de hook): invariante vazia.
    $sourceRoot = "app/src/main/java/br/gov/sp/pcsp/launcher/"
    $sourcesRaw = (& git -C $root -c core.safecrlf=false ls-files --cached --others --exclude-standard -- $sourceRoot 2>$null | Out-String).Trim()
    if ([string]::IsNullOrWhiteSpace($sourcesRaw)) {
        return Complete-Run -Note "MODULE-MAP.md ausente e nenhum fonte de produção: invariante vazia"
    }
    Add-Failure "MODULE-MAP.md ausente na raiz do repositório com fontes de produção"
    return Complete-Run
}

$mapDoc = Read-Doc -Path $mapPath
$mapText = $mapDoc.Text

# ---------- 2. bloco canônico do mapa ----------

$mapBlock = Get-BlockState -Text $mapText
switch ($mapBlock.State) {
    "absent" { Add-Failure "bloco canônico ausente no MODULE-MAP.md (marcadores $beginMarker / $endMarker)" }
    "embedded" { Add-Failure "marcador do bloco canônico fora de linha própria no MODULE-MAP.md" }
    "duplicated" { Add-Failure "marcadores do bloco canônico duplicados ou fora de ordem no MODULE-MAP.md" }
}
if ($script:failures.Count -eq 0) {
    $script:blockLength = $mapBlock.Text.Length
    foreach ($problem in @(Test-BlockCuration -Block $mapBlock.Text)) { Add-Failure ("bloco canônico inválido: {0}" -f $problem) }
}

# ---------- 3. tabela de rotas ----------

$mapLines = @((Get-LineSpans -Text $mapText) | ForEach-Object { $mapText.Substring($_.Start, $_.Length) })
$routesIndex = -1
for ($i = 0; $i -lt $mapLines.Count; $i++) {
    if ($mapLines[$i].Trim() -ceq ("## " + $routesHeading)) { $routesIndex = $i; break }
}
if ($routesIndex -lt 0) {
    Add-Failure ("MODULE-MAP.md sem a seção '## {0}'" -f $routesHeading)
} else {
    $blockStartLine = -1
    for ($i = 0; $i -lt $mapLines.Count; $i++) {
        if ($mapLines[$i].Trim() -ceq $beginMarker) { $blockStartLine = $i; break }
    }
    if ($blockStartLine -ge 0 -and $blockStartLine -lt $routesIndex) {
        Add-Failure "bloco canônico deve ficar depois da seção de rotas (manutenção)"
    }

    $sectionLines = New-Object System.Collections.Generic.List[string]
    for ($i = $routesIndex + 1; $i -lt $mapLines.Count; $i++) {
        if ($mapLines[$i] -match '^##\s+') { break }
        $sectionLines.Add($mapLines[$i]) | Out-Null
    }
    $tableRows = @($sectionLines | Where-Object { $_.Trim().StartsWith("|") })
    if ($tableRows.Count -lt 2) {
        Add-Failure ("seção '## {0}' sem tabela (cabeçalho + ao menos uma rota)" -f $routesHeading)
    } else {
        $header = @(Split-Row -Row $tableRows[0])
        if ($header.Count -ne 4) {
            Add-Failure ("cabeçalho da tabela de rotas deve ter 4 colunas (id | pedido/sinônimos | primeiro arquivo | prova/teste ou guia); encontrado {0}" -f $header.Count)
        } elseif ($header[0].Trim() -cne "id") {
            Add-Failure ("primeira coluna da tabela de rotas deve ser 'id'; encontrado '{0}'" -f $header[0])
        } else {
            $linkPattern = '\[[^\]]+\]\(([^)]+)\)'
            for ($r = 1; $r -lt $tableRows.Count; $r++) {
                if ($tableRows[$r].Trim() -match '^\|?\s*:?-{3,}') { continue }
                $lineNumber = $routesIndex + 1 + ($r + 1)
                $cells = @(Split-Row -Row $tableRows[$r])
                if ($cells.Count -lt 1 -or [string]::IsNullOrWhiteSpace($cells[0])) {
                    Add-Failure ("linha {0}: sem a coluna id" -f $lineNumber)
                    continue
                }
                $id = $cells[0].Trim()
                if ($id -cmatch '`') { Add-Failure ("linha {0}: id com crase ('{1}')" -f $lineNumber, $id) }
                if ($id -cnotmatch '^[a-z0-9]+(?:-[a-z0-9]+)*$') { Add-Failure ("linha {0}: id fora do kebab-case ASCII ('{1}')" -f $lineNumber, $id) }
                elseif ($script:routeIds.Contains($id)) { Add-Failure ("linha {0}: id duplicado ('{1}')" -f $lineNumber, $id) }
                else { $script:routeIds.Add($id) | Out-Null }
                if ($cells.Count -ne 4) {
                    Add-Failure ("linha {0}: {1} coluna(s) em vez de 4" -f $lineNumber, $cells.Count)
                    continue
                }
                if ([string]::IsNullOrWhiteSpace($cells[1])) { Add-Failure ("linha {0}: pedido/sinônimos vazio" -f $lineNumber) }
                foreach ($column in 2, 3) {
                    $links = @([regex]::Matches($cells[$column], $linkPattern) | ForEach-Object { $_.Groups[1].Value })
                    if ($links.Count -eq 0) {
                        Add-Failure ("linha {0}: coluna {1} sem link Markdown relativo" -f $lineNumber, ($column + 1))
                        continue
                    }
                    foreach ($link in $links) {
                        foreach ($issue in @(Test-LinkTarget -Target $link -MapRelative "MODULE-MAP.md")) {
                            Add-Failure ("linha {0}: {1}" -f $lineNumber, $issue)
                        }
                    }
                }
            }
            if ($script:routeIds.Count -eq 0) { Add-Failure "tabela de rotas sem nenhuma rota" }
        }
    }
}

# ---------- 4. espelho no AGENTS ----------

$agentsDoc = if (Test-Path -LiteralPath $agentsPath -PathType Leaf) { Read-Doc -Path $agentsPath } else { $null }
$agentsBlock = if ($null -ne $agentsDoc) { Get-BlockState -Text $agentsDoc.Text } else { [pscustomobject]@{ State = "absent"; Text = ""; Start = -1; End = -1 } }
# Comparação com EOL normalizado: mapa e AGENTS podem usar convenções opostas
# (checkout com core.autocrlf, editor que normaliza só um dos dois). Comparar
# bytes crus deixava o -Sync regravando sempre e o check em drift eterno.
function Test-SameBlock {
    param([string]$Left, [string]$Right)
    return (($Left -replace "`r`n", "`n") -ceq ($Right -replace "`r`n", "`n"))
}

$mirror = switch ($agentsBlock.State) {
    "ok" { if (Test-SameBlock -Left $agentsBlock.Text -Right $mapBlock.Text) { "ok" } else { "drift" } }
    "absent" { "missing" }
    default { "drift" }
}
$script:mirror = $mirror

if ($Sync) {
    if ($script:failures.Count -gt 0) {
        Add-Failure "sync recusado: corrija o mapa/rotas antes de espelhar (nada foi escrito)"
        return Complete-Run
    }
    if ($mirror -eq "ok") { return Complete-Run -Note "espelho já idêntico: nada a fazer" }
    if ($null -eq $agentsDoc) {
        Add-Failure "AGENTS.md ausente na raiz: o espelho exige o arquivo existente (nada foi criado)"
        return Complete-Run
    }
    if ($agentsBlock.State -ne "ok") {
        Add-Failure "AGENTS.md sem par ÚNICO de marcadores em linha própria: nada foi escrito"
        return Complete-Run
    }
    # Só o miolo do par é trocado; prefixo e sufixo saem byte a byte.
    $prefix = $agentsDoc.Text.Substring(0, $agentsBlock.Start)
    $suffix = $agentsDoc.Text.Substring($agentsBlock.End)
    $region = $agentsBlock.Text
    $eol = if ($region.Contains("`r`n")) { "`r`n" } elseif ($agentsDoc.Text.Contains("`r`n")) { "`r`n" } else { "`n" }
    $blockText = $mapBlock.Text -replace "`r`n", "`n"
    if ($eol -eq "`r`n") { $blockText = $blockText -replace "`n", "`r`n" }
    $updated = $prefix + $blockText + $suffix
    # Bloco já equivalente (inclusive com EOL oposto): não escreve e não mente
    # dizendo que sincronizou — quem decide commit confia em `synced`.
    if (Test-SameBlock -Left ($updated -replace "`r`n", "`n") -Right $agentsDoc.Text) {
        $script:mirror = "ok"
        return Complete-Run -Note "espelho já idêntico (EOL normalizado): nada a fazer"
    }
    if ($updated -ceq $agentsDoc.Text) {
        $script:mirror = "ok"
        return Complete-Run -Note "espelho já idêntico: nada a fazer"
    }
    Write-Doc -Path $agentsPath -Text $updated -HasBom $agentsDoc.HasBom
    $script:synced = $true
    $verify = Get-BlockState -Text (Read-Doc -Path $agentsPath).Text
    if ($verify.State -ne "ok" -or -not (Test-SameBlock -Left $verify.Text -Right $blockText)) {
        Add-Failure "sync não produziu o bloco esperado no AGENTS.md"
        return Complete-Run
    }
    $script:mirror = "ok"
    return Complete-Run
}

if ($agentsBlock.State -ne "ok") {
    $why = switch ($agentsBlock.State) {
        "absent" { "AGENTS.md sem o bloco canônico (rode -Sync com o mapa válido)" }
        "embedded" { "marcador do bloco no AGENTS.md fora de linha própria" }
        default { "marcadores do bloco no AGENTS.md duplicados ou fora de ordem" }
    }
    Add-Failure $why
} elseif ($mirror -ne "ok") {
    Add-Failure "bloco canônico do AGENTS.md divergiu do MODULE-MAP.md: rode scripts/check-code-map.ps1 -Sync"
}

return Complete-Run
