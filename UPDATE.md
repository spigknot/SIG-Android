# UPDATE.md — Procedimento completo de geração de nova versão (SIG Android)

> Este documento é a FONTE DA VERDADE para gerar e publicar uma nova versão do SIG Android.
> Siga EXATAMENTE esta ordem. Cada passo tem comandos literais, verificações e os
> pitfalls já vividos. Se um passo falhar, NÃO pule — resolva conforme a seção
> "Pitfalls e resolução".

---

## 0. Visão geral do fluxo

```
bump da versão (3 lugares) → worktree nova da main publicada → build (test+lint+assemble, --rerun em cada tarefa) → commit fixado em $commitVersao → branch release/<versão> → PR + CI verde → push direto na main + CI verde → teste no emulador → GitHub (sig.apk, tag no $commitVersao) → O:\ (opcional) → conferência SHA-256 e oferta de atualização no emulador
```

- **Distribuição do APK**: GitHub Releases (`spigknot/SIG-Android`), asset `sig.apk` — cada versão vira uma release nova e o histórico é preservado (NUNCA deletar releases anteriores). A mais recente fica marcada `Latest` e é a que o update checker oferece.
- **Dependências nativas** (ffmpeg/whisper/silero/**onnxruntime do Granite**, baixadas na 1ª execução): Cloudflare R2, SEMPRE no bucket `sig-android` (`https://pub-6476622beda24c82875cb84f11f660ea.r2.dev/sig-android-dependencies-v2-<abi>.zip`). Os ZIPs são versionados separadamente e NÃO são regenerados a cada release somente do APK. **O APK NÃO embute o ONNX Runtime** (o `app/build.gradle` exclui `libonnxruntime*.so` via `packaging.jniLibs.excludes`) — o `NativeDependencyManager.activateIfInstalled` seta `onnxruntime.native.path` para o `libDir` do pacote, e o loader do ONNX carrega as duas libs de lá. O Google Drive está APOSENTADO para o app novo (APKs antigos ainda usam o Drive — não mexer nos arquivos de lá enquanto houver APKs antigos em campo).
- **Credenciais R2**: usar um `release/r2_config.json` local e ignorado pelo Git (modelo em `release/r2_config.example.json`), com `endpoint`, `access_key_id`, `secret_access_key` da chave dedicada ao bucket `sig-android` E TAMBÉM `bucket: "sig-android"` + `public_base: "https://pub-6476622beda24c82875cb84f11f660ea.r2.dev"` (completar com esses campos — o SIG Android usa SOMENTE o bucket `sig-android`; NUNCA usar o `r2_config.json` do SIG Windows, que aponta para o bucket `sig` de outro projeto). Não gravar tokens `cfat...` no projeto.
- **Verificação de atualização**: o app consulta `releases/latest` do GitHub na abertura (silencioso) e compara com o `APP_VERSION` embutido — por isso o bump do `APP_VERSION` é OBRIGATÓRIO a cada versão.

## 0.1 Contexto essencial

- **Repositório e worktree de lançamento**: `D:\Projetos\SIG` é o checkout de desenvolvimento/WIP e NÃO é usado para lançar. O lançamento parte de uma worktree NOVA da `main` publicada (`git fetch origin main`; `git worktree add --detach <pasta>\arvore origin/main`, com `local.properties` copiado do checkout existente). O terminal é bash/MSYS — caminhos `C:/...` viram glob no `gh`, use `cd` no diretório e caminhos relativos `./arquivo`.
- **Branch**: `main` é a publicada. O commit da versão vai primeiro para a branch `release/<versão>` (`git push origin HEAD:refs/heads/release/<versão>`), com PR e CI verde; só então o MESMO commit avança a `main` por push direto sem `--force`, e o CI verde da `main` vem antes da release.
- **Versão nova**: a versão atual está em TRÊS lugares (todos precisam subir juntos):
  1. `app/src/main/java/br/gov/sp/pcsp/launcher/AppUpdateChecker.kt` → `const val APP_VERSION = "YYYYMMDD_NNN"`
  2. `app/build.gradle` → `versionCode` (incrementar em 1)
  3. `app/build.gradle` → `versionName` (incrementar em 1)
- **Formato da versão**: `YYYYMMDD_NNN`. Se a última versão for do MESMO dia, é o número sequencial seguinte (ex.: `20260823_001` → `20260823_002`); se o dia MUDOU, reinicie em `_001` com a data de hoje (ex.: `20260911_001` → `20260914_001`) — nunca continue a numeração do dia anterior. O `APP_VERSION` usa underscore; a comparação do checker ignora `_`/`-` (tags antigas como `20260817-002` continuam válidas).
- **APK de saída**: `app/build/outputs/apk/debug/app-debug.apk`.
- **Destino O:\**: `O:\sig.apk` (MESMO nome sempre). O `O:\` é unidade de rede que às vezes está desmontada — se o `cp` falhar, IGNORAR (é o destino menos importante) e seguir com o GitHub.

## 0.2 Regras obrigatórias (não negociáveis)

1. **Build com o gate completo**: `./gradlew :app:testDebugUnitTest --rerun :app:lintDebug --rerun :app:assembleDebug --rerun` — os TRÊS juntos, com `--rerun` depois de CADA tarefa (assembleDebug sozinho prova só compilação; `--rerun` só no fim deixa teste/lint em UP-TO-DATE). Critério: `BUILD SUCCESSFUL`. NUNCA publicar com FAIL.
2. **Bump em 3 lugares** (seção 2) — esquecer o `APP_VERSION` quebra o update checker (o app novo se ofereceria a própria versão como atualização).
3. **APK no GitHub SEMPRE**: asset com o nome exato `sig.apk`, tag = `YYYYMMDD_NNN`. Histórico preservado — NUNCA deletar releases anteriores; a nova vira `Latest` automaticamente (não usar `--latest=false` nem marcar como pre-release, senão o update checker não a oferece).
4. **APK no O:\** com o nome fixo `sig.apk`; falha de envio para O:\ → ignorar e seguir (menos importante).
5. **Verificar o SHA-256 do asset publicado** contra o build local (lição: o GitHub já serviu APK velho — nunca confiar em data/aparência).
6. **PR + CI verde antes da main, e CI verde da main antes da release**: o commit da versão vai primeiro para `release/<versão>`; só depois de o PR e o CI da `main` passarem no mesmo commit a release é criada.
7. **NUNCA embutir chaves de API** no código/APK (campos nascem vazios; o usuário digita nas configurações). Não commitar `local.properties`, `release/r2_config.json` nem `app/src/main/assets` com segredos.
8. **NUNCA `System.load` manual** das libs do pacote nativo (SIGSEGV) — o FFmpegKit carrega via `sig.native.library.dir`. `smart-exception-java 0.2.1` é OBRIGATÓRIO no build.gradle (vacina `FfmpegKitClasspathTest`).
9. **Pacote nativo é condicional**: em release somente do APK, quando `NativeDependencyManager.kt` e o contrato dos ZIPs não mudaram, NÃO gerar, verificar localmente ou republicar ZIPs. Se houver mudança nativa, executar o fluxo de geração/aceitação antes de promover APK ou pacote.
10. Não inventar resultados nem números: tudo que for reportado deve vir da saída real dos comandos.
11. Se QUALQUER etapa executada falhar: PARE imediatamente e reporte o erro exato (mensagem + o comando que falhou), sem tentar contornar por conta própria fora deste documento.
12. Ao terminar, revise e atualize este documento se algo divergiu (seção 9 — Manutenção do documento).

## 1. Pré-requisitos (antes de começar)

1. **`gh` autenticado** como `spigknot`: `gh auth status` (se falhar: `gh auth login`).
2. **Java/Gradle OK**: o build usa o wrapper `./gradlew` (nada a instalar).
3. **Worktree NOVA a partir da `main` publicada (não usar `D:\Projetos\SIG`)**: `git fetch origin main`; `git worktree add --detach <pasta>\arvore origin/main`; copiar `local.properties` do checkout existente (só `sdk.dir`); conferir `git status --short` vazio. Nunca `git reset`/`checkout --`/limpeza ampla; WIP alheio não entra no lançamento.
4. **Credenciais R2 quando houver publicação nativa**: manter `release/r2_config.json` local com a chave dedicada ao bucket `sig-android`. Copiar somente `endpoint`, `access_key_id` e `secret_access_key`; o upload deve forçar `bucket = sig-android` e nunca reutilizar `bucket`/`public_base` de outro projeto. Uma release somente do APK não exige upload R2.

## 2. Bump da versão (3 lugares, SEMPRE juntos)

Calcular a próxima versão: mesma data de hoje, número sequencial seguinte (ex.: `20260823_001` → `20260823_002`).

```bash
# 2.1 AppUpdateChecker.kt (a versão que o update checker compara)
#     editar: const val APP_VERSION = "YYYYMMDD_NNN"
# 2.2 build.gradle — versionCode += 1 (ex.: 27 -> 28)
# 2.3 build.gradle — versionName (ex.: "1.464" -> "1.465")
```

Confirmar que a versão NOVA é a MESMA nos 3 lugares.

Se esta for uma release somente do APK, confirmar que `NativeDependencyManager.kt`
e o contrato dos ZIPs não foram alterados. Nesse caso, os pacotes existentes no
R2 serão reutilizados; não gerar ZIPs locais.

Quando o diff tocar arquivos publicados no R2 (pacote NPU, QAIRT ou nativo),
verificar ANTES do bump: `HEAD` do objeto com o tamanho declarado, download com
SHA-256 igual ao constante do código e, se o ZIP tiver `manifest.json`, bytes e
SHA-256 de CADA arquivo listado. Divergência = parar e reportar; nunca publicar
APK que referencia artefato divergente.

## 3. Build (gate completo)

Antes do build, **revisão semântica do mapa**: este fluxo altera recurso (tela,
ferramenta, contrato ou dono de regra)? Então a linha da rota afetada em
`MODULE-MAP.md#rotas-por-tarefa` precisa apontar para o arquivo e a prova ainda
válidos. Se mudou, atualize a linha e rode, nesta ordem:

```powershell
pwsh -File scripts/check-code-map.ps1 -Sync   # espelha o bloco canônico no AGENTS.md
pwsh -File scripts/check-code-map.ps1 -Quiet  # rotas + espelho, precisa sair 0
pwsh -File scripts/check-module-map.ps1 -Quiet
```

`-Sync` é o único comando que escreve no `AGENTS.md` (só o bloco entre
`code-map:begin`/`code-map:end`, conteúdo curado ≤ 900 caracteres) e é idempotente;
o gate nunca autoedita o mapa. Falha de rota (link quebrado, id fora do kebab-case,
coluna a menos) ou de drift do espelho bloqueia o commit: corrija a origem, nunca o
espelho à mão.

Se a mudança afetar as instruções ou a busca, rode `pwsh -File scripts/check-context-budget.ps1 -Quiet`.
O verificador limita o `AGENTS.md` a 5.000 bytes e confere o `.ignore`; ajuste o filtro, não apague evidências para passar. Isso não substitui nenhuma etapa de release.

`check-module-map.ps1` enumera `git ls-files --cached --others --exclude-standard`:
fonte WIP **não rastreada** também precisa de linha no mapa e KDoc — não espere o
`git add` para descobrir isso, e não cite no mapa arquivo que ainda não existe.

```bash
cd "<worktree-de-lancamento>"
./gradlew :app:testDebugUnitTest --rerun :app:lintDebug --rerun :app:assembleDebug --rerun --console=plain
```

- **Critério de sucesso**: `BUILD SUCCESSFUL` no final. NÃO é sucesso se houver qualquer `FAIL`/`e:` (erro de compilação Kotlin aparece como `e: file:///...kt:NNN`).
- ⚠️ **Nunca encadear** `cp`/`commit` com um pipeline que engole o exit code (`... | grep | head` retorna 0 mesmo com build quebrado). Checar `BUILD SUCCESSFUL` na saída ANTES de prosseguir.
- APK gerado: `app/build/outputs/apk/debug/app-debug.apk`.
- Este fluxo é de release somente do APK. A geração e a aceitação dos ZIPs
  nativos só entram se a etapa 2 detectar mudança em `NativeDependencyManager.kt`
  ou no contrato do pacote nativo.

### 3.1 Atualização focal do Whisper nativo

Quando somente o Whisper muda, preservar por conteúdo todos os demais componentes
do último pacote publicado, inclusive o SKEL Hexagon da ferramenta Texto. Após
o build nativo NORMAL, gerar o pacote focal com a base autenticada pelo contrato
ainda vigente (exemplo desta versão: v13 → v14):

```powershell
.\gradlew.bat :app:assembleDebug -PbuildNativeComponents=true -PsigWhisperDiag=false --console=plain
.\scripts\build-android-native-dependencies.ps1 -Version 14 -WhisperOnlyBaseVersion 13 -OutputDirectory native-dependencies\build\v14-candidate
```

O modo focal autentica os ZIPs base pelo SHA do NativeDependencyManager, verifica
cada arquivo do manifesto e substitui apenas lib/libsig_whisper.so por ABI, além
do manifesto de versão. Não sobrescreve ZIP preparado nem reconstrói o llama.
Atualizar COMPONENT_VERSION/URLs/SHA/tamanhos e o detalhamento por ABI a partir
dos ZIPs finais; executar verify-native-dependencies para a nova versão e depois
repetir o gate completo **sem** buildNativeComponents para o APK distribuído.
Não publicar o APK intermediário que embute as bibliotecas do build nativo.
Usar sempre números de versão novos e verificar que os objetos remotos ainda não
existem antes do upload; conservar os pacotes publicados anteriores.

## 4. APK no O:\ (opcional — falha pode ser ignorada)

```bash
cd "<worktree-de-lancamento>"
test -d /o/                  # conferir montagem sem pipeline que mascara erro
cp app/build/outputs/apk/debug/app-debug.apk "/o/sig.apk" && echo "APK copiado"
```

- **Mesmo nome sempre** (`sig.apk`).
- Se o `cp` falhar (unidade desmontada): **ignorar** e seguir para o commit — o destino importante é o GitHub.

## 5. Commit na worktree, branch de versão, PR e main

```powershell
cd "<worktree-de-lancamento>"
git add -u                 # tracked; NAO usar -A (byproducts da raiz entram por engano — pitfall da tabela)
# se a versao criar arquivos NOVOS, adicionar nominalmente (git add caminho/arquivo)
git commit -m "Versao YYYYMMDD_NNN: <descrição curta>"
$commitVersao = (git rev-parse HEAD).Trim()
git merge-base --is-ancestor origin/main $commitVersao
git push origin HEAD:refs/heads/release/$versao
```

- **Commit da versão fixado em variável:** leia `$commitVersao = (git rev-parse HEAD).Trim()` **dentro da worktree de lançamento**, logo depois do commit; use esse valor nas conferências (como `merge-base --is-ancestor origin/main $commitVersao`), no push direto para a `main` (`git push origin "${commitVersao}:refs/heads/main"`), na comparação com `origin/main`/`headSha` do CI e no `--target` da release/tag. Nunca use `git -C <outro-checkout> ... HEAD` (o HEAD de `D:\Projetos\SIG` é outro).
- **Branch de versão:** envie com `git push origin HEAD:refs/heads/release/$versao` (em worktree detached, `git push -u origin HEAD:release/...` falha com "not a full refname"; o `refs/heads/` completo evita isso) e abra o PR para `main`. Espere o workflow `SIG validation` verde com `headSha == $commitVersao`.
- **Só então avance a `main`:** `git fetch origin main`; confirme que `origin/main` continua no commit esperado e é ancestral de `$commitVersao`; faça `git push origin "${commitVersao}:refs/heads/main"` (sem `--force`); espere o CI de `push` da `main` verde no MESMO `$commitVersao` antes de criar a tag/release. O PR aparece como `MERGED` por fast-forward (`mergeCommit.oid == $commitVersao`): sem merge commit, sem squash e sem `gh pr merge`.
- **Build limpo e teste no emulador antes de publicar:** com a `main` verde, use o APK de um build limpo do commit exato (`./gradlew clean :app:assembleDebug --console=plain` numa worktree nova em `$commitVersao`). Num emulador (não em telefone pessoal), instale o APK antigo da release anterior, abra, altere uma preferência visível e faça `adb install -r` do APK novo. Confira a versão nova na tela e em `dumpsys package`, a preferência mantida, Configurações/Modelos locais/Ocorrência/Transcrição abrindo e o logcat sem crash/ANR. Só publique depois disso.
- Não commitar: `local.properties`, chaves, `.gradle/`, `build/` (verificar `git status` antes do add se necessário).
- **WIP alheio fora do índice** (ex.: Granite): o pre-commit bloqueia — seguir o fluxo do pitfall da tabela: backup dos arquivos + `git restore -- <tracked>` (e mover o untracked para fora) + commit + `cp` de volta, conferindo o hash antes/depois. **Sem `git stash` e sem `--no-verify`.** (Executado assim na `20260914_001`: `WIP_OK True`.)
- ⚠️ Se houver trabalho legítimo FORA do índice (ex.: código Granite WIP que o
  usuário pediu para não commitar), o pre-commit do harness
  (`scripts/check-staged-snapshot.ps1`, contrato `sig-staged-snapshot/v1`)
  bloqueia o commit — `git add` apenas os arquivos da versão e tire o arquivo
  alheio do caminho **sem `git stash` e sem `--no-verify`**: backup do arquivo
  (`git hash-object` antes/depois), `git restore -- <arquivo>`, commit (o gate
  roda normal), `cp` do backup de volta. `git stash push -- <path>` NÃO limita
  quando o pathspec é vazio e engole a árvore inteira (ver pitfall na tabela).

## 6. GitHub Releases (asset `sig.apk` — SEMPRE renomear)

Só criar depois do CI verde da `main` no `$commitVersao` e do teste no emulador.

```bash
cd "<worktree-de-lancamento>/app/build/outputs/apk/debug"
cp app-debug.apk sig.apk    # o nome do arquivo local vira o nome do asset
gh release create YYYYMMDD_NNN sig.apk \
  --repo spigknot/SIG-Android --title "SIG Android YYYYMMDD_NNN" --notes "<descrição>" \
  --target "$commitVersao"
```

- **Tag fixada no commit conferido:** o `--target "$commitVersao"` amarra a tag ao mesmo commit que teve PR, CI da `main` e teste no emulador verdes — nunca use o `HEAD` de outro checkout.
- **O nome do asset é o nome do arquivo local**: subir `app-debug.apk` cria um asset `app-debug.apk` (errado). SEMPRE renomear para `sig.apk` antes.
- Se a release ficar em draft (upload interrompido): `gh release edit YYYYMMDD_NNN --repo spigknot/SIG-Android --draft=false`.
- **Histórico preservado (desde 2026-09-07)**: NUNCA deletar releases anteriores — cada `gh release create` adiciona uma release nova e a mais recente vira `Latest` automaticamente. Não usar `gh release delete` no fluxo normal (só em caso excepcional, ex.: vazamento de chave, com aprovação explícita).

- ⚠️ Não encadear `create`/`upload` com `&&` após um passo que pode falhar — a cadeia corta no primeiro erro. Separar os passos ou usar `;`.

## 7. Verificação final (antes de declarar pronto)

1. `gh release list --repo spigknot/SIG-Android` → versão nova no topo, marcada `Latest`, com as anteriores preservadas abaixo.
2. `gh release view YYYYMMDD_NNN --repo spigknot/SIG-Android --json assets` → asset `sig.apk` presente.
3. **SHA-256 do asset publicado == build local** (obrigatório):

```bash
python -c "
import urllib.request, hashlib
url = 'https://github.com/spigknot/SIG-Android/releases/download/YYYYMMDD_NNN/sig.apk'
remote = hashlib.sha256(urllib.request.urlopen(url).read()).hexdigest()
local = hashlib.sha256(open('app/build/outputs/apk/debug/app-debug.apk','rb').read()).hexdigest()
print('asset :', remote); print('local :', local); print('OK' if remote == local else 'DIVERGE!')
"
```

4. `git status` limpo (push feito).
5. O `APP_VERSION` do APK novo == a tag da release (senão o update checker se ofereceria a própria versão).
6. **Oferta de atualização conferida no emulador (depois de publicar):** desinstale o app, instale do zero o APK antigo (release anterior), abra e confira a oferta com a versão nova (`AppUpdateChecker: release_check outcome=update_available`); depois faça `adb install -r` do APK novo, abra e confira que ele NÃO oferece atualização (`outcome=no_update_not_newer`). Detecte a oferta pelo texto (ex.: "Uma nova versão do SIG está disponível (YYYYMMDD_NNN)"), não pelo rótulo do botão; logcat sem crash/ANR nas duas fases.

## 8. Entrega (relatório final obrigatório)

Ao concluir, reportar APENAS valores reais das saídas dos comandos:

1. A versão publicada (`YYYYMMDD_NNN`).
2. O resultado do build (`BUILD SUCCESSFUL` + testes/lint OK).
3. O link da release do GitHub.
4. O hash do commit (`git rev-parse HEAD`).
5. O SHA-256 do asset vs local (`OK` ou `DIVERGE!`).
6. Se o APK foi copiado para O:\ ou se foi ignorado (falha da unidade).

Se QUALQUER etapa falhar: PARE imediatamente e reporte o erro exato (mensagem + o comando que falhou), sem tentar contornar por conta própria fora deste documento.

## 9. Manutenção do documento (obrigatório)

Ao terminar, revise este `UPDATE.md`: se QUALQUER passo divergir do que foi
documentado, ou se você encontrou um pitfall novo (erro, atalho, detalhe de
ambiente), ATUALIZE este documento para refletir a realidade e inclua o
pitfall na tabela de resolução — no mesmo commit da versão. Este documento é
a fonte da verdade e deve evoluir com a prática.

---

## Pitfalls e resolução (já vividos — não repetir)

| Sintoma | Causa | Resolução |
|---|---|---|
| Gate falha em `code-map-consistency` | item novo/renomeado no app sem atualizar a rota, ou bloco do `AGENTS.md` editado à mão | corrigir a linha da rota em `MODULE-MAP.md#rotas-por-tarefa` e rodar `pwsh -File scripts/check-code-map.ps1 -Sync`; nunca editar o bloco do AGENTS à mão |
| `code-map` passa no disco mas o commit falha | o gate lê o índice/working tree, e o `AGENTS.md` sincronizado ficou fora do stage | conferir `git status` do `AGENTS.md` e do `MODULE-MAP.md` antes do commit |
| NativeDepsOfficialFixturesTest acusa fixtures de OUTRA versão | COMPONENT_VERSION avançou, mas os ZIPs ignorados de teste/classpath ainda são da versão anterior | Preservar ZIPs antigos fora do diretório de fixtures e dos recursos de build; copiar os ZIPs novos aceitos para app/src/test/resources/native-deps e repetir os três gates. Nunca desativar o teste/Assume nem publicar com a falha. |
| Build nativo falha no embed_kernel.py com UnicodeDecodeError/charmap/cp1252 | Python no Windows usou a codificação local para kernels UTF-8 | Abrir entrada e saída explicitamente com encoding="utf-8" no gerador; saída newline="\n". Repetir build NORMAL e gates antes da publicação; não remover kernels nem mudar a pausa OpenCL para contornar o erro. |
| `'return' is prohibited here` no Kotlin | `return` não-local dentro de lambda de `use { }` | usar `return@use` (retorno local ao lambda) |
| `Thread { }` não executa | faltou o `.start()` (build passa, bloco nunca roda) | `Thread { ... }.start()` sempre |
| Asset na release com nome errado (`app-debug.apk`) | `gh release upload` usa o NOME DO ARQUIVO LOCAL | renomear para `sig.apk` antes do upload |
| APK da release "antigo" (usuário baixou versão velha) | upload substituiu? não — criou asset novo; ou subiu build velho | verificar SEMPRE o SHA-256 do asset vs build local (seção 7.3) |
| Passo com `&&` não executa o seguinte | cadeia corta no primeiro erro | separar passos ou usar `;` |
| Build "passou" mas commit saiu quebrado | pipeline `... | grep | head` engole o exit code | checar `BUILD SUCCESSFUL` na saída ANTES do cp/commit (seção 3) |
| App se oferece a própria versão como atualização | `APP_VERSION` do `AppUpdateChecker.kt` não foi bumpado | bump nos 3 lugares (seção 2) |
| Ferramentas ffmpeg falham no aparelho | pacote nativo ausente/corrompido; ou `smart-exception-java` removido do build.gradle (NoClassDefFoundError em runtime, build passa) | manter `com.arthenica:smart-exception-java:0.2.1`; ver logcat `SigNative`; o download nativo vem do R2 na 1ª exec |
| `AccessDenied` no bucket R2 `sig-android` | credencial de outro projeto ou escopo incorreto | usar a chave dedicada ao bucket `sig-android`; as credenciais do SIG Windows e do SIG Android são diferentes |
| Upload aparece no bucket errado | configuração compartilhada trouxe `bucket`/`public_base` de outro projeto | usar somente as credenciais S3 e forçar `bucket = sig-android` e a URL `pub-6476622beda24c82875cb84f11f660ea.r2.dev` |
| `RequestTimeTooSkewed` no R2 | relógio do Windows dessincronizado (w32time parado; >15 min de diferença) | `powershell -c "Start-Service w32time; w32tm /resync"` (elevação); conferir `date -u` vs `curl -sI https://api.cloudflare.com \| grep -i ^date:` |
| ZIPs de dependências locais ausentes ou com SHA diferente | a release é somente do APK, ou há reconstruções locais; os ZIPs nativos são versionados separadamente | em release somente do APK, reutilizar os ZIPs já publicados no R2; se o pacote nativo mudou, gerar e aceitar os arquivos que batem com `NativeDependencyManager.kt` antes de publicar |
| `O:\` desmontada no cp | unidade de rede indisponível | ignorar (destino menos importante); seguir com commit/GitHub |
| `ls -la /o/sig.apk` mostra tamanho MENOR que o local (ex.: 8.020.385 × local igual, ou valor velho) e dá susto | cache de diretório do SMB — o `ls` pode ler tamanho desatualizado mesmo com a cópia íntegra | conferir SEMPRE por conteúdo: `md5sum /o/sig.apk` vs `md5sum` do APK local (iguais = cópia certa); nunca julgar pela coluna de tamanho |
| `git add -A` puxa logs/byproducts da raiz (`*.log`, `.args`, dumps) | sessões deixam artefatos untracked na raiz | `git add -u` + arquivos novos do WIP nominalmente; conferir `git status` antes |
| Build falha com `Gradle build daemon has been stopped ... garbage collector is thrashing` | daemon reaproveitado estourou o heap (512 MiB) em builds seguidos; falha de ambiente, não de código | `./gradlew --stop` e rodar o mesmo gate de novo; só vale como retry se o gate já passou verde antes |
| Gate interrompido com `Gradle build daemon has been stopped: stop command received`, inclusive com `--no-daemon` | uma ordem de parada alcançou o daemon de uso único no registro compartilhado; `--no-daemon` sozinho ainda pode criar uma JVM auxiliar | após autorização para retomar, usar `GRADLE_USER_HOME` privado no scratch, tanto no gate quanto no commit/hook, e `GRADLE_OPTS=-Dorg.gradle.daemon=false`; repetir os três gates com `--no-daemon`. Para reutilizar downloads no Windows, junctions somente de `caches` e `wrapper` para o cache existente; NUNCA compartilhar a pasta `daemon` nem copiar credenciais/configuração de usuário. Não parar processos de outras sessões, não usar resultados parciais; exigir exit 0 e `BUILD SUCCESSFUL` |
| `SmartInsertNativeTest` falha com `invalid block size: 1` no FLAC usando FFmpeg 9.0.1 do PATH do Hermes | o executável host injetado tem comportamento diferente do FFmpeg 8.0.1 já distribuído no SIG Windows; a mesma invocação/fixtures falha no 9.0.1 e passa no 8.0.1 | conferir `ffmpeg -version` e `ffprobe -version`, registrar a comparação sem alterar o app, e usar `D:/Projetos/SIG Windows/dist` no início do PATH tanto no gate quanto no processo de commit/hook. Reexecutar TODOS os testes/lint/assemble; não desativar testes nem ocultar a falha. Isso fixa apenas o ambiente de teste host, não troca os binários Android/nativos publicados |
| `D:/Projetos/SIG Windows/dist` no PATH não faz o `ffmpeg` NATIVO resolver 8.0.1 | o MSYS quebra a entrada na conversão para processos nativos (`D:/` vira `D` + resto; `cmd /c "echo %PATH%"` mostra o lixo) | copiar `ffmpeg.exe`+`ffprobe.exe` 8.0.1 para dir SEM espaços e prefixar em forma POSIX (`export PATH=/c/.../ff801:$PATH`); conferir com `cmd /c "ffmpeg -version"` (8.0.1) antes do gate; usar o mesmo PATH no commit/hook |
| Commit bloqueado: "commit bloqueado: N arquivo(s) tracked fora do índice" | pre-commit do harness (`check-staged-snapshot.ps1`) exige working tree == índice para inputs de build; trabalho legítimo fora do índice (ex.: Granite WIP não commitado) dispara o bloqueio | `git add` apenas os arquivos da versão e tirar o arquivo alheio do caminho com **backup + `git restore -- <arquivo>` + commit + `cp` de volta** (conferir `git hash-object` antes/depois). NUNCA `--no-verify` (pula o gate) e NUNCA `git stash push` com pathspec vazio — ele engole a árvore inteira |
| `git stash push -- <path>` levou TODA a árvore (e o commit morreu por timeout) | pathspec vazio/errado no stash não limita o escopo; timeout de shell mata o hook no meio e deixa stash + índice sujos | recuperar com `git show 'stash@{0}:<arquivo>'` conferindo o hash contra o backup, `cp` de volta, `git restore --staged <arquivo>` e `git stash drop`; daí em diante usar o fluxo backup + `git restore` (acima) |
| `cp /o/sig.apk` falha com "No such file or directory" (release 20261005_001) | O: = SMB do celular (`\\100.108.27.64\Celular`) caiu — o tailnet/adaptador desmonta a unidade sem aviso (pitfall #57) | IGNORAR (UPDATE.md §4 — destino menos importante); seguir com commit/GitHub. O APK local em `app/build/outputs/apk/debug/sig.apk` é a fonte. `ls /o/` ANTES do `cp` para conferir montagem |
| `assembleDebug` "UP-TO-DATE" após commit que só mudou docs/relatório | o APK já reflete o código (build anterior ao commit de doc-only) — Gradle não reempacota sem mudança de fonte | Se precisar provar que o APK == HEAD, fazer `./gradlew clean :app:assembleDebug` (rebuild completo, ~1min); o APK de saída tem o mesmo SHA quando só docs mudaram |
| Dependência nativa baixando do Drive | `NativeDependencyManager.kt` com URL antiga | usar `https://pub-6476622beda24c82875cb84f11f660ea.r2.dev/sig-android-dependencies-v2-<abi>.zip` |
| HEAD/GET no `pub-*.r2.dev` devolve 403 só para o script de verificação | Cloudflare recusa o UA padrão `Python-urllib/3.x`; `curl` e o app passam | enviar `User-Agent` de navegador (ou usar `curl`); conferir `Content-Length` por HEAD, baixar e comparar SHA-256, e validar `manifest.json` (bytes+SHA por arquivo) quando o ZIP tiver um |
| Transcrição no emulador morre em segundos com `UnknownHostException: Unable to resolve host "servidor"` | o nome `servidor` só existe no arquivo hosts do PC (`100.70.207.12`); o emulador tem resolução própria e não enxerga esse arquivo (e não dá para editar `/system/etc/hosts`: build de produção) | subir o emulador com `-dns-server 100.100.100.100` (o MagicDNS responde o nome curto E o FQDN) e conferir com `adb shell ping -c 2 -W 3 servidor` antes de testar o APK |
| `EPERM` ao salvar TXT do Whisper/Ocorrência ou ao enviar texto para gerenciador de arquivos | Android com armazenamento segmentado: a pasta pública `SIG` não está autorizada e `ACTION_SEND` recebeu somente `EXTRA_TEXT` | usar o diretório externo privado como fallback e compartilhar um `.txt` real por `FileProvider`/`EXTRA_STREAM`; exportar para a pasta escolhida via SAF |
| Commit saiu com a MENSAGEM de outra mudança (conteúdo correto) | script de commit reaproveitado de uma mudança anterior sem reescrever a mensagem | escrever a mensagem `Versao YYYYMMDD_NNN: ...` NOVO padrão no script a cada uso — corrigir depois exige force push (proibido) |
| Versão gerada de madrugada com a data do DIA ANTERIOR (ex.: `20260924_004` publicada 01:29 local do dia 25) | a regra usa a data LOCAL (`America/Sao_Paulo`), mas o carimbo do GitHub Releases é UTC — de madrugada os dois divergem (04:29 UTC = 01:29 local) | conferir `date +%F` (local) antes do bump: se o dia local mudou, reiniciar em `_001` com a data de HOJE — nunca continuar a numeração do dia anterior |
| `git push` trava vários minutos sem imprimir nada e `origin/main` não muda | o credential helper (GCM) fica esperando prompt de credencial invisível nesta sessão não interativa; o `git-credential-helper-sel.exe` fica pendurado | `GIT_TERMINAL_PROMPT=0 GCM_INTERACTIVE=never git -c credential.helper= -c http.extraheader="Authorization: Basic $(printf 'x-access-token:%s' "$(gh auth token)" | base64 -w0)" push origin main` — sem prompt, sem gravar token no config |
| `gh release create --notes-file /tmp/...` falha com "arquivo não encontrado" | o `gh` é binário NATIVO e não entende caminho MSYS (`/tmp/...`); o bash resolve o mesmo caminho | passar o caminho Windows explícito: `--notes-file "C:/Users/<user>/AppData/Local/hermes/cache/scratch/notas.md"` |
| `rg` devolve "IO error / Arquivo não encontrado" em arquivo que o `ls` mostra | `rg` é nativo: caminho MSYS (`/tmp/x.log`) não é traduzido | usar `grep` (do git-bash) ou o caminho Windows `C:/Users/...` |
| `taskkill //F //IM git.exe` → "Argumento/opção inválido" | o MSYS converte `//F` em `/F` e o taskkill não entende | usar `taskkill /F /IM git.exe /T` com o caminho do Windows, ou encerrar pelo `process(action="kill")` |
| Tela com WIP de outra sessão no mesmo repo: o pre-commit exige árvore limpa, mas o WIP alheio mistura no mesmo arquivo | o gate exige working tree == índice para os inputs de build; a release também exige o gate | backup dos arquivos alheios (`git hash-object` antes/depois) + `git restore -- <arquivos>`; **desfazer o commit errado** não é opção (force push proibido) — então isolar ANTES de commitar. Arquivos não rastreados de build input precisam **sair** do caminho (`mv` para fora do repo). Se um arquivo tiver o trabalho de duas sessões (ex.: manifesto com duas mudanças), o commit precisa da **seleção manual** do trecho (`patch`), não do arquivo inteiro |
| Mudança de outra sessão no CONTRATO do pacote nativo (`COMPONENT_VERSION`) misturada com o WIP | a seção 2 exige gerar/verificar os ZIPs antes de promover o APK | decidir com o dono ANTES de commitar; se a release for "somente o APK", reverter o arquivo do contrato para o valor publicado e conferir que `NativeDependencyManager.kt` está sem diff no commit |
| `build-android-native-dependencies.ps1` RE-LINKA o `libsig_llama.so` a cada execução (e o link sai UNSTRIPPED, ~96 MB) | o script roda `cmake -S -B` (reconfigure) + `cmake --build` incondicionalmente; o link refaz o `.so` sem strip e usa essa versão no ZIP | se a release exige libs strippadas: stripar DEPOIS de rodar o script e RECONSTRUIR o ZIP substituindo a entry `lib/libsig_llama.so` + atualizar o `manifest.json` interno (script Python em `docs/opencl-hymt2/`, ver PILOTO/STATUS) — o verify compara com o `NativeDependencyManager.kt`, então os tamanhos/SHA do manifest precisam ser os FINAIS |
| ZIP do pacote sai ~14 MB maior que o necessário (o script usa `CompressionLevel::Fastest`) | `CreateFromDirectory` do .NET com Fastest comprime mal libs de código | re-zipar com deflate nível 6 (Python `zipfile compresslevel=6`) mantendo as MESMAS entries/ordem — v11: 58,5 MB (Fastest) → 43,9 MB (nível 6) no arm64, menor até que o v10 |
| Build/release morre no meio com exit `1073807364` e log sem `BUILD SUCCESSFUL`/`BUILD_RC` | Windows Update reiniciou o PC no meio do gate (event 1074 `MoUsoCoreWorker.exe`/`MoNotificationUx.exe`, motivo "planejado"; 6006 logo antes do boot) — não é falha do Gradle | conferir os eventos 1074/6006/6008/41 antes de acusar o build; refazer o gate completo (o APK parcial em `outputs` pode ter mtime do build morto); pausar as atualizações do Windows pelas Configurações durante janelas de release |
| APK em `app/build/outputs` com mtime POSTERIOR ao log do último gate verde (origem não rastreada — outra sessão/rebuild) | nunca publicar APK cuja origem não é o gate verde | conferir mtime+contexto do APK contra o log do gate; se não corresponder, refazer o gate completo e publicar só o APK resultante |
| `LiveStreamReferenceSuiteTest` falha em worktree nova com `core.autocrlf=false`: `ComparisonFailure` esperado `ceb614b5…` (36.320 B, CRLF), observado `185b6f80…` (34.930 B, LF) em `app/src/test/resources/asw0b/resultados-asw0b.json` | o teste confere o SHA-256 dos BYTES do recurso e o selo só vale em CRLF; sem regra no `.gitattributes` o checkout depende do `core.autocrlf` | fixar SÓ esse arquivo com `app/src/test/resources/asw0b/resultados-asw0b.json text eol=crlf` no `.gitattributes` (selo, conteúdo e teste intocados); provar em dois checkouts novos, `core.autocrlf` true e false: mesmos bytes/selo `ceb614b5…` e classe verde. Não converter à mão nem depender do `git add` local |
| CI da `main` falha em `Asw7e4PreviaFalaTest > sondaNaoPassaNaFrenteDeBlocoFechado` com `ConcurrentModificationException` em `gate.keys.mapIndexed` (o PR e o gate local podem passar antes) | `gate.keys` é `Collections.synchronizedList`; o teste itera a lista sem segurar o lock enquanto a thread da porta ainda acrescenta sondas | ler uma cópia dentro de `synchronized(gate.keys) { gate.keys.toList() }` antes de iterar — mesma correção em `Asw7e2SessaoInteiraTest` (thread da porta viva) e em `GeminiSttRealApiTest` (callback WebSocket vivo até `socket.close`); nos demais usos de `synchronizedList` auditados a leitura ocorre depois de `join`/latch ou com a porta já drenada. Não mudar asserção/espera nem ignorar o teste: demo determinística do padrão antigo (CME) e 50 execuções seguidas verdes com a cópia |

---

## Contexto da transição (histórico)

- `20260817-002`: última versão com numeração antiga (`YYYYMMDD-NNN` com hífen) e dependências no Google Drive.
- `20260823_001`: primeira com a numeração do Windows (`YYYYMMDD_NNN`), dependências nativas no Cloudflare R2 (bucket `sig-android`), verificação de atualização via GitHub (`AppUpdateChecker`), e publicação "commit + push + APK no GitHub + O:\" como regra permanente.
- O Drive mantém os ZIPs de dependências por um tempo (APKs antigos ainda apontam para lá); quando não houver mais APKs antigos em campo, os arquivos do Drive podem ser removidos.
- Um APK antigo (sem o update checker) só atualiza manualmente; um APK novo (com o checker) avisa na abertura quando `releases/latest` for maior que o `APP_VERSION` dele.
- `20260907`: fim da regra "só a versão atual" — releases passam a ser cumulativas (histórico preservado, nunca deletar a anterior; a nova vira `Latest` automaticamente).
