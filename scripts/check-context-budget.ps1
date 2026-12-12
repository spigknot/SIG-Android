# Orçamento de contexto do repositório (somente leitura, fail-closed):
#  (a) AGENTS.md da raiz <= 5000 bytes UTF-8;
#  (b) .ignore presente na raiz;
#  (c) todo arquivo existente do working tree que seja código sob docs/, instrução
#      aninhada ou texto/código >= 200 KB precisa estar coberto pelo .ignore,
#      exceto a allowlist curta de fontes próprias legítimas;
#  (d) padrão do .ignore que não casa com nada existente é obsoleto => falha.
# A cobertura usa `git check-ignore` (não reimplementa glob). Nunca escreve nada.
# Perf: sem loop PowerShell padrão×arquivo com cmdlet por arquivo; universo em
# 1 subprocesso (`ls-files -z`); cobertura em 1 subprocesso; obsolescência em
# 1 `-v` no scratch por rodada de ponto fixo (casos comuns = ~3 no total).
param(
    [string]$RepositoryRoot = "",
    [switch]$Quiet,
    [switch]$Json
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

# Ambiente de hook (git commit) injeta GIT_DIR/GIT_INDEX_FILE/etc.: com eles,
# `git -C <scratch> init` inicializaria o repo REAL (gravando core.bare=true
# na config comum) e `ls-files --others` falharia "must be run in a work
# tree". Este processo é efêmero: limpar as variáveis e deixar o git
# descobrir a árvore pelo -C normalmente.
foreach ($name in @("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY", "GIT_COMMON_DIR", "GIT_NAMESPACE")) {
    Remove-Item -Path "env:$name" -ErrorAction SilentlyContinue
}

if ([string]::IsNullOrWhiteSpace($RepositoryRoot)) {
    $RepositoryRoot = Split-Path -Parent $PSScriptRoot
}
$root = (Resolve-Path -LiteralPath $RepositoryRoot).Path
$agentsPath = Join-Path $root "AGENTS.md"
$ignorePath = Join-Path $root ".ignore"

$agentsLimit = 5000
$bigBytes = 200 * 1024
$preview = 10

$codeExt = New-Object System.Collections.Generic.HashSet[string]([StringComparer]::OrdinalIgnoreCase)
foreach ($e in @('.kt', '.java', '.c', '.cc', '.cpp', '.h', '.hpp', '.py', '.ps1', '.sh', '.gradle', '.kts', '.js')) { [void]$codeExt.Add($e) }
$bigExt = New-Object System.Collections.Generic.HashSet[string]([StringComparer]::OrdinalIgnoreCase)
foreach ($e in @('.md', '.txt', '.json', '.jsonl', '.log', '.csv', '.xml', '.yml', '.yaml', '.py', '.ps1', '.sh', '.kt', '.java', '.c', '.cpp', '.h')) { [void]$bigExt.Add($e) }

# Fontes próprias legítimas: código de produção, testes, recursos e scripts do
# repositório nunca são exigidos no .ignore (a busca PRECISA alcançá-los).
$allowPrefixes = @(
    'app/src/main/java/',
    'app/src/main/assets/',
    'app/src/main/cpp/llama-jni/',
    'app/src/main/res/',
    'app/src/test/java/',
    'app/src/androidTest/',
    'scripts/',
    '.githooks/',
    '.github/',
    'gradle/',
    'docs/agents/',
    'docs/validation/'
)
$allowFiles = @('AGENTS.md', 'UPDATE.md', 'MODULE-MAP.md',
    'docs/especialista/PARECER-R47-E-PROMPT-R48-ROTA-COHORT-E-EXPORT.txt',
    'docs/especialista/PARECER-R48-E-PROMPT-R49-RAMO-REAL-HMX-E-ACT.txt',
    'docs/especialista/PARECER-R49-E-PROMPT-R50-ENUM-BLOCK-E-GETTER-OBSERVAVEL.txt',
    'docs/especialista/PARECER-R50-E-PROMPT-R51-ACT-POSICIONAL-E-REPLAY-REAL.txt',
    'docs/especialista/PARECER-R51-E-PROMPT-R52-REPACK-CONFIRMADO-E-VACINAS-REPRODUZIVEIS.txt')

# Registro documental da bancada: parecer, decisão, manifesto, selo, relatório e
# plano são o texto permanente da rodada (o bruto é que é cache). Ficam fora da
# exigência de cobertura; o .ignore não os esconde.
$allowDocSegments = @('/pareceres/', '/decisoes/', '/decisões/', '/manifestos/', '/selos/', '/relatorios/', '/relatórios/', '/planos/')

$script:failures = New-Object System.Collections.Generic.List[string]
$script:agentsBytes = 0
$script:covered = 0
$script:checked = 0
$script:scratch = $null

function Complete-Run {
    param([string]$Note = "")
    if ($script:scratch -and [IO.Directory]::Exists($script:scratch)) {
        Remove-Item -LiteralPath $script:scratch -Recurse -Force -ErrorAction SilentlyContinue
        $script:scratch = $null
    }
    $status = if ($script:failures.Count -eq 0) { "pass" } else { "fail" }
    $result = [ordered]@{
        contract     = "sig-context-budget/v1"
        status       = $status
        exitCode     = if ($status -eq "pass") { 0 } else { 2 }
        agentsBytes  = $script:agentsBytes
        agentsLimit  = $agentsLimit
        checkedFiles = $script:checked
        coveredFiles = $script:covered
        comparison   = "agents-budget+ignore-coverage"
    }
    if ($Note) { $result["note"] = $Note }
    if ($script:failures.Count -gt 0) {
        $result["diagnostics"] = @($script:failures)
        $result["diagnostic"] = $script:failures[0]
    }
    if ($Json) {
        $result | ConvertTo-Json -Depth 5 -Compress
    } elseif ($status -eq "pass") {
        if (-not $Quiet) { Write-Output ("PASS: AGENTS.md {0} B (teto {1}); .ignore cobre {2}/{3} arquivos" -f $script:agentsBytes, $agentsLimit, $script:covered, $script:checked) }
    } elseif (-not $Quiet) {
        foreach ($failure in $script:failures) { [Console]::Error.WriteLine(("commit bloqueado: {0}" -f $failure)) }
    }
    exit $result["exitCode"]
}

function Add-Failure {
    param([string]$Diagnostic)
    $script:failures.Add($Diagnostic) | Out-Null
}

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

function Invoke-GitCheckIgnore {
    param([string]$GitDir, [string]$ExcludesFile, [string[]]$Candidates, [switch]$Verbose)
    if ($Candidates.Count -eq 0) { return @() }
    $tmp = [IO.Path]::GetTempPath()
    $inFile = Join-Path $tmp ("cb-in-" + [Guid]::NewGuid().ToString("N") + ".txt")
    $outFile = Join-Path $tmp ("cb-out-" + [Guid]::NewGuid().ToString("N") + ".txt")
    try {
        [IO.File]::WriteAllText($inFile, ($Candidates -join "`n"), $utf8NoBom)
        $vFlag = if ($Verbose) { " -v" } else { "" }
        $null = & cmd /c "git -C `"$GitDir`" -c core.excludesFile=`"$ExcludesFile`" -c core.quotepath=false check-ignore$($vFlag) --no-index --stdin < `"$inFile`" > `"$outFile`" 2>nul"
        if (-not [IO.File]::Exists($outFile)) { return @() }
        return @([IO.File]::ReadAllLines($outFile, [System.Text.Encoding]::UTF8) | Where-Object { $_ -and $_.Trim() })
    } finally {
        Remove-Item -LiteralPath $inFile -Force -ErrorAction SilentlyContinue
        Remove-Item -LiteralPath $outFile -Force -ErrorAction SilentlyContinue
    }
}

# ---------- (a) AGENTS.md ----------

if (-not [IO.File]::Exists($agentsPath)) {
    Add-Failure "AGENTS.md ausente na raiz"
} else {
    $script:agentsBytes = ([System.IO.FileInfo]::new($agentsPath)).Length
    if ($script:agentsBytes -gt $agentsLimit) {
        Add-Failure ("AGENTS.md com {0} bytes (teto {1}): mova o que é condicional para UPDATE.md/docs/agents e deixe 1 linha de regra + ponteiro" -f $script:agentsBytes, $agentsLimit)
    }
}

# ---------- (b) .ignore ----------

if (-not [IO.File]::Exists($ignorePath)) {
    Add-Failure ".ignore ausente na raiz: a busca do agente varreria evidência bruta e código copiado"
    return Complete-Run
}

# Scratch isolado para o casamento: sem .gitignore do repo real, só o .ignore
# vale — igual à busca (no ripgrep a precedência do .ignore é maior; negação do
# .gitignore não reabre o que o .ignore cobre). Verificado via `rg --files`.
$script:scratch = Join-Path ([IO.Path]::GetTempPath()) ("cb-scratch-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $script:scratch | Out-Null
& git -C $script:scratch init -q *> $null

# ---------- (c) cobertura ----------

# Universo único e versionável, numa só enumeração: rastreados + demais
# arquivos não-ignorados do working tree (`--cached --others`), `-z` para
# nomes UTF-8 arbitrários (leitura em bytes, sem varredura de disco e sem um
# processo Git por arquivo). Só entra arquivo que existe em disco: ignorado
# apenas local nunca mascara obsolescência, e entrada só no índice sem o
# arquivo não conta. Falha do Git fecha o gate; conjunto vazio com Git OK
# não é erro.
$universeTmp = Join-Path ([IO.Path]::GetTempPath()) ("cb-univ-" + [Guid]::NewGuid().ToString("N") + ".bin")
$listed = New-Object System.Collections.Generic.List[string]
try {
    $null = & cmd /c "git -C `"$root`" ls-files -z --cached --others --exclude-standard > `"$universeTmp`" 2>nul"
    if ($LASTEXITCODE -ne 0) { Add-Failure "não foi possível enumerar o working tree via git"; return Complete-Run }
    if ([IO.File]::Exists($universeTmp)) {
        $rawBytes = [IO.File]::ReadAllBytes($universeTmp)
        if ($rawBytes.Length -gt 0) {
            $start = 0
            for ($bi = 0; $bi -le $rawBytes.Length; $bi++) {
                if ($bi -eq $rawBytes.Length -or $rawBytes[$bi] -eq 0) {
                    if ($bi -gt $start) {
                        $listed.Add([System.Text.Encoding]::UTF8.GetString($rawBytes, $start, $bi - $start))
                    }
                    $start = $bi + 1
                }
            }
        }
    }
} finally {
    Remove-Item -LiteralPath $universeTmp -Force -ErrorAction SilentlyContinue
}

$sep = [IO.Path]::DirectorySeparatorChar
$existingRels = New-Object System.Collections.Generic.List[string]
$allSet = New-Object System.Collections.Generic.HashSet[string]([StringComparer]::Ordinal)
foreach ($rel in $listed) {
    if ([string]::IsNullOrWhiteSpace($rel)) { continue }
    if (-not $allSet.Add($rel)) { continue }
    $full = $root + $sep + ($rel -replace '/', $sep)
    if (-not [IO.File]::Exists($full)) { continue }
    $existingRels.Add($rel) | Out-Null
}
$allRels = $existingRels

$required = New-Object System.Collections.Generic.List[string]
$requiredWhy = New-Object System.Collections.Generic.List[string]
foreach ($rel in $existingRels) {
    $slash = $rel.LastIndexOf('/')
    $leaf = if ($slash -ge 0) { $rel.Substring($slash + 1) } else { $rel }
    $dot = $leaf.LastIndexOf('.')
    $ext = if ($dot -ge 0) { $leaf.Substring($dot) } else { "" }

    # Guia aninhado vale mesmo sob prefixo permitido: só a raiz é allowlist.
    $isGuide = $leaf.Equals("AGENTS.md", [StringComparison]::OrdinalIgnoreCase) -or $leaf.Equals("CLAUDE.md", [StringComparison]::OrdinalIgnoreCase)
    $isRootFile = ($allowFiles -contains $rel)
    if ($isGuide -and -not $isRootFile) {
        $required.Add($rel) | Out-Null
        $requiredWhy.Add("instrução aninhada") | Out-Null
        continue
    }

    $allowed = $isRootFile
    if (-not $allowed) {
        foreach ($prefix in $allowPrefixes) { if ($rel.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) { $allowed = $true; break } }
    }
    if (-not $allowed -and $rel.StartsWith("docs/", [StringComparison]::OrdinalIgnoreCase)) {
        $probe = "/" + $rel + "/"
        foreach ($segment in $allowDocSegments) {
            if ($probe.IndexOf($segment, [StringComparison]::OrdinalIgnoreCase) -ge 0) { $allowed = $true; break }
        }
    }
    if ($allowed) { continue }

    $why = $null
    if ($rel.StartsWith("docs/", [StringComparison]::OrdinalIgnoreCase) -and $codeExt.Contains($ext)) { $why = "código sob docs/" }
    if ($why) {
        $required.Add($rel) | Out-Null
        $requiredWhy.Add($why) | Out-Null
        continue
    }
    if ($bigExt.Contains($ext)) {
        $full = $root + $sep + ($rel -replace '/', $sep)
        try { $len = ([System.IO.FileInfo]::new($full)).Length } catch { continue }
        if ($len -ge $bigBytes) {
            $required.Add($rel) | Out-Null
            $requiredWhy.Add("arquivo >= 200 KB") | Out-Null
        }
    }
}

$script:checked = $required.Count
$coveredList = Invoke-GitCheckIgnore -GitDir $script:scratch -ExcludesFile $ignorePath -Candidates @($required)
$coveredSet = New-Object System.Collections.Generic.HashSet[string]([StringComparer]::Ordinal)
foreach ($c in $coveredList) { [void]$coveredSet.Add($c.Trim()) }
$script:covered = 0
for ($ri = 0; $ri -lt $required.Count; $ri++) {
    if ($coveredSet.Contains($required[$ri])) { $script:covered++; continue }
    Add-Failure ("{0} descoberto pelo .ignore ({1})" -f $required[$ri], $requiredWhy[$ri])
}

# ---------- (c2) guia efetivamente visível (reabertura por .ignore filho) ----------
# A busca real (rg --files) respeita hierarquia: `!` no filho reabre o que a raiz
# esconde, inclusive via `.ignore` ignorado/não-listado que o git não vê mas o rg
# honra. O casamento (c) usa só a raiz (scratch), então guia reaberto vira falso
# verde. Checagem efetiva em lote, só com candidatos guia: o rg lista o que a busca
# vê; guia aninhado visível falha com o caminho do guia. Controles: `!outro.txt`
# e `!AGENTS.md`+`AGENTS.md` continuam ocultos (PASS); `!AGENTS.md` sozinho lista (FAIL).
# Exit 1 = conjunto vazio válido (nada visível); >=2 = erro do rg (fail-closed).
$guideRels = New-Object System.Collections.Generic.List[string]
foreach ($rel in $existingRels) {
    $slash = $rel.LastIndexOf('/')
    $leaf = if ($slash -ge 0) { $rel.Substring($slash + 1) } else { $rel }
    $isGuide = $leaf.Equals("AGENTS.md", [StringComparison]::OrdinalIgnoreCase) -or $leaf.Equals("CLAUDE.md", [StringComparison]::OrdinalIgnoreCase)
    if (-not $isGuide) { continue }
    if ($allowFiles -contains $rel) { continue }
    $guideRels.Add($rel) | Out-Null
}
if ($guideRels.Count -gt 0) {
    $rgExe = $null
    try { $rgExe = (Get-Command rg.exe -ErrorAction SilentlyContinue).Source } catch { $rgExe = $null }
    if (-not $rgExe) {
        try { $rgExe = (Get-Command rg -ErrorAction SilentlyContinue).Source } catch { $rgExe = $null }
    }
    if (-not $rgExe) {
        Add-Failure "rg ausente: não foi possível provar guia oculto efetivo"
    } else {
        $rgOut = Join-Path ([IO.Path]::GetTempPath()) ("cb-rg-" + [Guid]::NewGuid().ToString("N") + ".txt")
        try {
            $null = & cmd /c "`"$rgExe`" --no-config --files --no-messages -- `"$root`" > `"$rgOut`" 2>nul"
            $rgCode = $LASTEXITCODE
            if ($rgCode -ge 2) {
                Add-Failure ("rg --files falhou (exit {0}): não foi possível provar guia oculto efetivo" -f $rgCode)
            } else {
                [string[]]$rgLines = @()
                if ([IO.File]::Exists($rgOut)) {
                    try { $rgLines = [IO.File]::ReadAllLines($rgOut, [System.Text.Encoding]::UTF8) } catch { $rgLines = @() }
                }
                $visibleSet = New-Object System.Collections.Generic.HashSet[string]([StringComparer]::OrdinalIgnoreCase)
                $rootPref1 = $root + [IO.Path]::DirectorySeparatorChar
                $rootPref2 = $root + '/'
                foreach ($rl in $rgLines) {
                    if ([string]::IsNullOrWhiteSpace($rl)) { continue }
                    $t = $rl.Trim()
                    $rel = $null
                    if ($t.StartsWith($rootPref1, [StringComparison]::OrdinalIgnoreCase)) {
                        $rel = $t.Substring($rootPref1.Length)
                    } elseif ($t.StartsWith($rootPref2, [StringComparison]::OrdinalIgnoreCase)) {
                        $rel = $t.Substring($rootPref2.Length)
                    } elseif ($t.StartsWith($root, [StringComparison]::OrdinalIgnoreCase)) {
                        $rel = $t.Substring($root.Length).TrimStart('\', '/')
                    } else {
                        continue
                    }
                    $rel = $rel -replace '\\', '/'
                    if (-not [string]::IsNullOrWhiteSpace($rel)) { [void]$visibleSet.Add($rel) }
                }
                foreach ($gr in $guideRels) {
                    if ($visibleSet.Contains($gr)) {
                        Add-Failure ("guia visível na busca (reaberto por .ignore filho?): {0}" -f $gr)
                    }
                }
            }
        } finally {
            Remove-Item -LiteralPath $rgOut -Force -ErrorAction SilentlyContinue
        }
    }
}

# ---------- (d) padrão obsoleto ----------

$patterns = New-Object System.Collections.Generic.List[string]
foreach ($line in ([IO.File]::ReadAllLines($ignorePath, [System.Text.Encoding]::UTF8))) {
    $t = $line.Trim()
    if (-not $t -or $t.StartsWith("#")) { continue }
    $patterns.Add($t) | Out-Null
}

# Diretório de artefato gerado (build/, .gradle/, node_modules/...) pode
# legitimamente não existir num clone limpo: a ausência não o torna obsoleto.
$generatedDirs = @(
    'build', '.gradle', '.kotlin', '.external', 'node_modules', '.pytest_cache',
    'venv', '__pycache__', '.idea', 'out', '.cache', 'dist'
)
$genSet = New-Object System.Collections.Generic.HashSet[string]([StringComparer]::OrdinalIgnoreCase)
foreach ($g in $generatedDirs) { [void]$genSet.Add($g) }

function Test-GeneratedPattern {
    param([string]$Pattern)
    $literal = ($Pattern -split '[*?\[]')[0].TrimEnd('/')
    if ([string]::IsNullOrWhiteSpace($literal)) { return $false }
    $leafName = $literal.Substring($literal.LastIndexOf('/') + 1)
    return $genSet.Contains($leafName)
}

$testable = New-Object System.Collections.Generic.List[int]
for ($i = 0; $i -lt $patterns.Count; $i++) {
    if (Test-GeneratedPattern -Pattern $patterns[$i]) { continue }
    $testable.Add($i) | Out-Null
}

# Pré-filtro seguro: só filtra por top quando DÁ PARA PROVAR 1º componente
# fixo e ancorado. Sem "/" (basename como `gerar.py`) ou só trailing
# (`evidencias/`) casa em qualquer profundidade; `**/` prefixo, `!` negação
# e `\` escape também impedem a prova. Nesses casos canFilter=false e o
# casamento roda no universo completo (custo ok, sem falso obsoleto).
# Superset-garantido: só entra no filtro quem é ancorado com head fixo.
$filterTops = New-Object System.Collections.Generic.HashSet[string]([StringComparer]::OrdinalIgnoreCase)
$canFilter = $true
foreach ($pi in $testable) {
    $pat = $patterns[$pi]
    if ($pat.StartsWith("!")) { $canFilter = $false; break }
    if ($pat.Contains("\")) { $canFilter = $false; break }
    $work = $pat
    $anchored = $false
    if ($work.StartsWith("/")) {
        $anchored = $true
        $work = $work.TrimStart('/')
        if ([string]::IsNullOrWhiteSpace($work)) { $canFilter = $false; break }
    }
    $noTrail = $work.TrimEnd('/')
    if ([string]::IsNullOrWhiteSpace($noTrail)) { $canFilter = $false; break }
    if (-not $anchored) {
        if ($noTrail.IndexOf('/') -lt 0) { $canFilter = $false; break }
        if ($noTrail.StartsWith("**/") -or $noTrail.StartsWith("**")) { $canFilter = $false; break }
    } else {
        if ($noTrail.StartsWith("**")) { $canFilter = $false; break }
    }
    $si = $noTrail.IndexOf('/')
    $head = if ($si -ge 0) { $noTrail.Substring(0, $si) } else { $noTrail }
    if ([string]::IsNullOrWhiteSpace($head)) { $canFilter = $false; break }
    if ($head.StartsWith("**")) { $canFilter = $false; break }
    if ($head.IndexOfAny(@('*', '?', '[')) -ge 0) { $canFilter = $false; break }
    [void]$filterTops.Add($head)
}
$matchRels = New-Object System.Collections.Generic.List[string]
if ($canFilter -and $filterTops.Count -gt 0) {
    foreach ($rel in $allRels) {
        $si = $rel.IndexOf('/')
        $top = if ($si -ge 0) { $rel.Substring(0, $si) } else { $rel }
        if ($filterTops.Contains($top)) { $matchRels.Add($rel) | Out-Null }
    }
} else {
    foreach ($rel in $allRels) { $matchRels.Add($rel) | Out-Null }
}

if ($testable.Count -gt 0 -and $matchRels.Count -gt 0) {
    # Reutiliza o scratch da cobertura (sem .gitignore do repo real).
    # Candidatos escritos UMA vez e reutilizados nas rodadas (evita regravar ~MBs).
    $candFile = Join-Path ([IO.Path]::GetTempPath()) ("cb-cand-" + [Guid]::NewGuid().ToString("N") + ".txt")
    [IO.File]::WriteAllText($candFile, (($matchRels -join "`n") + "`n"), $utf8NoBom)
    try {
        $roundFile = Join-Path ([IO.Path]::GetTempPath()) ("cb-round-" + [Guid]::NewGuid().ToString("N") + ".txt")
        $roundIdx = New-Object System.Collections.Generic.List[int]
        foreach ($pi in $testable) { $roundIdx.Add($pi) | Out-Null }
        try {
            # Ponto fixo: cada rodada prova pelo menos o último padrão que casa
            # (o `-v` sempre atribui ao último que casa); o resto cai para a
            # próxima rodada com o arquivo combinado dos ainda-não-provados.
            # Sombreamento entre eles se resolve sozinho, sem 1 subprocesso por padrão.
            while ($roundIdx.Count -gt 0) {
                $sb = New-Object System.Text.StringBuilder
                foreach ($pi in $roundIdx) { [void]$sb.Append($patterns[$pi]).Append("`n") }
                [IO.File]::WriteAllText($roundFile, $sb.ToString(), $utf8NoBom)
                $roundOut = Join-Path ([IO.Path]::GetTempPath()) ("cb-rout-" + [Guid]::NewGuid().ToString("N") + ".txt")
                try {
                    $null = & cmd /c "git -C `"$($script:scratch)`" -c core.excludesFile=`"$roundFile`" -c core.quotepath=false check-ignore -v --no-index --stdin < `"$candFile`" > `"$roundOut`" 2>nul"
                    $roundHits = New-Object System.Collections.Generic.HashSet[int]
                    if ([IO.File]::Exists($roundOut)) {
                        foreach ($vl in ([IO.File]::ReadAllLines($roundOut, [System.Text.Encoding]::UTF8))) {
                            if ([string]::IsNullOrWhiteSpace($vl)) { continue }
                            $tab = $vl.IndexOf("`t")
                            if ($tab -lt 0) { continue }
                            $q = $vl.IndexOf('":')
                            if ($q -lt 0) { continue }
                            $rest = $vl.Substring($q + 2, $tab - ($q + 2))
                            $ci = $rest.IndexOf(':')
                            if ($ci -lt 0) { continue }
                            $ln = 0
                            if ([int]::TryParse($rest.Substring(0, $ci), [ref]$ln) -and $ln -ge 1 -and $ln -le $roundIdx.Count) {
                                [void]$roundHits.Add($roundIdx[$ln - 1])
                            }
                        }
                    }
                } finally {
                    Remove-Item -LiteralPath $roundOut -Force -ErrorAction SilentlyContinue
                }
                if ($roundHits.Count -eq 0) { break }
                $next = New-Object System.Collections.Generic.List[int]
                foreach ($pi in $roundIdx) { if (-not $roundHits.Contains($pi)) { $next.Add($pi) | Out-Null } }
                if ($next.Count -eq $roundIdx.Count) { break }
                $roundIdx = $next
            }
            foreach ($pi in $roundIdx) {
                Add-Failure ("padrão obsoleto no .ignore (não casa com nada existente): {0}" -f $patterns[$pi])
            }
        } finally {
            Remove-Item -LiteralPath $roundFile -Force -ErrorAction SilentlyContinue
        }
    } finally {
        Remove-Item -LiteralPath $candFile -Force -ErrorAction SilentlyContinue
    }
} elseif ($testable.Count -gt 0) {
    foreach ($pi in $testable) {
        Add-Failure ("padrão obsoleto no .ignore (não casa com nada existente): {0}" -f $patterns[$pi])
    }
}

return Complete-Run
