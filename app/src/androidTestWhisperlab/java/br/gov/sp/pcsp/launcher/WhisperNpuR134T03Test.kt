package br.gov.sp.pcsp.launcher

import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R134/T03 — TELA, INSTALAÇÃO e ROLLBACK no PJA110 (corrige a R133).
 *
 * Lacunas fechadas em relação à R133:
 * - S1 media `bytesEmDisco` em vez do cache de download; aqui o progresso é
 *   medido no ZIP do `cacheDir` (`npu-<base>-v<versao>.zip`) e no texto do
 *   diálogo; o pacote do `tiny` é movido com backup SHA antes e restaurado no
 *   fim; o job final prova `pedida=htp`, `efetiva=htp`, `rota=htp-float` e
 *   `snapshot=ok`;
 * - S2 instala de verdade o `small` pela URL pública (na R133 ele já estava
 *   instalado e levou 880 ms): move o pacote antes, com backup SHA;
 * - S3 roda a célula corrigida (verificador falso recusa só o pacote novo);
 * - todas as sessões gravam token único, `apk_sha256`, logcat do próprio PID
 *   e `ort-rota pedida`/`efetiva` em todo job ([CelulaR134]).
 */
class WhisperNpuR134T03Test {

    private val c = CelulaR134("r134-t03")

    private val ctx = c.ctx

    private val prefs
        get() = ctx.getSharedPreferences("whisper", android.content.Context.MODE_PRIVATE)

    /** `probe.wav` do APK de teste, conferido contra o pino da R126. */
    private val shaProbeEsperado = "a2e9c1d11cff7e47bfbf75462f21ce23cb7663fcf19df1e9cf628334b3296540"

    private fun clipePinvado(): File {
        val destino = File(ctx.cacheDir, "r134-probe.wav")
        InstrumentationRegistry.getInstrumentation().context.assets.open("probe.wav").use { fonte ->
            destino.outputStream().use { fonte.copyTo(it) }
        }
        assertEquals(
            "SHA do probe.wav tem de ser o pinado",
            shaProbeEsperado, c.sha256(destino.readBytes()),
        )
        return destino
    }

    /** Ativa o export ORT do modelo (sem isso o despacho recusa: ativa=small). */
    private fun insumosOrt(modelo: String) {
        val ativacao = runCatching {
            WhisperOrtPackageInstaller.ativar(
                WhisperOrtPackageFlow.raiz(ctx),
                WhisperOrtModelCatalog.identity(modelo),
                WhisperOrtModelCatalog.conjuntoPara(modelo),
            )
        }
        val ort = runCatching { WhisperOrtPackageFlow.estado(ctx, modelo) }
            .getOrElse { WhisperOrtPackageFlow.Estado.Invalido("estado: ${it.message}") }
        c.anotar("insumos-ort-$modelo", mapOf(
            "ativar" to ativacao.fold({ it.toString() }, { "ERRO: ${it.message}" }),
            "ort" to ort.toString(),
        ))
        assertTrue("pacote ORT do $modelo tem de estar pronto — $ort", ort is WhisperOrtPackageFlow.Estado.Pronto)
        // R134 (padrão dos pares R133): sem iniciar, temPacoteFloat=false no
        // primeiro despacho do processo e a rota degrada para CPU.
        WhisperOrtHtpRota.iniciar(ctx)
    }

    /** Regressão de campo: pacote instalado deve ser selecionável antes do primeiro job. */
    @Test
    fun tinyInstaladoSelecionaNpuSemJobAnteriorNemNovoDownload() {
        val modelo = WhisperNpuModelos.TINY.id
        assertTrue("pré-condição: pacote tiny instalado", WhisperNpuFloatPacotes.prontoRapido(ctx, modelo))
        val hardwareAnterior = prefs.getString("ort_hardware", null)
        val motorAnterior = if (prefs.contains("whisper_engine_cpp")) {
            prefs.getBoolean("whisper_engine_cpp", false)
        } else null
        try {
            prefs.edit().putBoolean("whisper_engine_cpp", false)
                .putString("ort_hardware", "CPU").commit()
            WhisperOrtHtpRota.reiniciarEstadoParaTeste()
            val intent = android.content.Intent(ctx, WhisperActivity::class.java)
                .putExtra("labModelLabel", "tiny")
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            ActivityScenario.launch<WhisperActivity>(intent).use {
                val seletor = By.res(ctx.packageName, "button_backend")
                assertTrue(device.wait(Until.hasObject(By.res(ctx.packageName, "button_model").text("tiny")), 5_000))
                device.findObject(seletor.text("CPU")).click()
                val item = device.wait(Until.findObject(By.text("NPU")), 5_000)
                assertNotNull("o menu tem de oferecer NPU", item)
                item!!.click()
                assertTrue(
                    "pacote já instalado: o clique deve selecionar NPU sem exibir Baixar",
                    device.wait(Until.hasObject(By.res(ctx.packageName, "button_backend").text("NPU")), 5_000),
                )
                assertEquals("NPU", hardwareSalvo())
            }
        } finally {
            prefs.edit().apply {
                if (hardwareAnterior == null) remove("ort_hardware") else putString("ort_hardware", hardwareAnterior)
                if (motorAnterior == null) remove("whisper_engine_cpp") else putBoolean("whisper_engine_cpp", motorAnterior)
            }.commit()
        }
    }

    /** Guarda de rota antes do job: NPU admitida ou sessão bloqueada com motivo. */
    private fun guardarRotaNpu(modelo: String) {
        val rotaNpu = WhisperOrtRoute.rotaParaModelo(modelo, WhisperSelectors.Hardware.NPU)
        c.anotar("rotas-$modelo", mapOf(
            "rota_npu" to rotaNpu,
            "motivo_rota" to runCatching { WhisperOrtHtpRota.motivoRota() }.getOrDefault("-"),
        ))
        assertTrue(
            "BLOQUEADO: rota NPU de $modelo degradou para $rotaNpu " +
                "(motivo=${runCatching { WhisperOrtHtpRota.motivoRota() }.getOrDefault("?")})",
            WhisperOrtHtpAdmissao.isHtp(rotaNpu),
        )
    }

    private fun armar(hardware: WhisperSelectors.Hardware) {
        prefs.edit().putString("ort_hardware", hardware.name).commit()
    }

    private fun hardwareSalvo(): String? =
        (ctx.getSharedPreferences("whisper", android.content.Context.MODE_PRIVATE).all as Map<*, *>)
            .entries.firstOrNull { it.key == "ort_hardware" }?.value as? String

    /** Despacha pelo MÉTODO DA TELA e espera o terminal do mesmo job. */
    private fun jobNpu(
        cenario: ActivityScenario<WhisperActivity>,
        clipe: File,
        modelo: String,
        rotulo: String,
    ): ResultadoJob = c.job(rotulo) {
        var job: WhisperOrtAdmission.Job? = null
        val pronto = CountDownLatch(1)
        cenario.onActivity { atividade ->
            job = atividade.despacharOrtParaTeste(Uri.fromFile(clipe), modelo) { pronto.countDown() }
        }
        val aceito = job
        assertNotNull("a tela tem de aceitar o job de $modelo", aceito)
        pronto.await(15, TimeUnit.MINUTES)
        val limite = System.currentTimeMillis() + 15 * 60 * 1000L
        while (System.currentTimeMillis() < limite &&
            aceito != null && WhisperOrtRoute.terminalDe(aceito) == null
        ) {
            Thread.sleep(200)
        }
        assertNotNull("o job de $modelo tem de ter terminal", aceito?.let { WhisperOrtRoute.terminalDe(it) })
    }

    /** Abre o menu de hardware com o MESMO gesto da R133. */
    private fun abrirMenuReal(device: UiDevice, cenario: ActivityScenario<WhisperActivity>) {
        val botao = device.wait(Until.hasObject(By.textContains("CPU")), 15_000) ||
            device.hasObject(By.textContains("Onnx"))
        assertTrue("a tela tem de estar montada para o clique no menu", botao)
        cenario.onActivity { atividade ->
            val metodo = WhisperActivity::class.java.getDeclaredMethod("showBackendMenu")
            metodo.isAccessible = true
            metodo.invoke(atividade)
        }
        device.waitForIdle()
    }

    /**
     * Abre o diálogo do modelo efetivo pelo MENU REAL; quando o popup não expõe
     * o item como objeto clicável, recorre à MESMA entrada fixa que o menu usa
     * e declara a via no recibo — nunca finge que o clique funcionou.
     */
    private fun dialogoDoNpu(
        device: UiDevice,
        cenario: ActivityScenario<WhisperActivity>,
        modelo: String,
    ): String {
        abrirMenuReal(device, cenario)
        if (device.wait(Until.hasObject(By.textContains("NPU")), 15_000) ||
            device.hasObject(By.textContains("NPU"))
        ) {
            device.findObject(By.textContains("NPU"))?.click()
            device.waitForIdle()
        }
        if (device.wait(Until.hasObject(By.textContains("AIXAR")), 15_000) ||
            device.hasObject(By.textContains("AGORA N"))
        ) {
            return "menu"
        }
        cenario.onActivity { atividade ->
            val metodo = WhisperActivity::class.java
                .getDeclaredMethod("oferecerAceleracaoNpuFloat", String::class.java)
            metodo.isAccessible = true
            metodo.invoke(atividade, modelo)
        }
        device.waitForIdle()
        val abriu = device.wait(Until.hasObject(By.textContains("AIXAR")), 20_000) ||
            device.hasObject(By.textContains("AGORA N"))
        assertTrue("o diálogo do modelo efetivo tem de abrir (menu ou porta fixa)", abriu)
        return "porta-fixa"
    }

    private fun shaDaArvore(dir: File): String =
        dir.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(dir).path }
            .joinToString(";") { "${it.relativeTo(dir).path}=${c.sha256(it)}" }

    private fun zipDeCache(contrato: WhisperNpuModelos.Contrato): File =
        File(ctx.cacheDir, "npu-${contrato.nomeBase}-v${contrato.versao}.zip")

    /**
     * Sessão 1 (`tiny`): raiz de teste sem pacote do `tiny` (mover com backup
     * SHA antes e restaurar no fim). Diálogo com bytes do contrato → `AGORA
     * NÃO` (0 bytes) → `BAIXAR` com progresso > 0 no cache → `Cancelar` antes
     * do commit (nada promovido) → `BAIXAR` completo → `Pronto` → 1 job
     * `NPU FP16` (`pedida=htp`, `efetiva=htp`, `rota=htp-float`, `snapshot=ok`).
     */
    @Test
    fun t03s1TinySemPacoteMenuAgoraNaoBaixarCancelarEJob() {
        val contrato = WhisperNpuModelos.TINY
        val modelo = contrato.id
        // Regra do menor (pura, sem aparelho): CPU explícita não baixa e
        // `NPU→CPU` é escolha inválida — nunca fallback silencioso.
        val cpuExplicita = WhisperNpuModelos.admitir(
            modelo, "SM8550", "OnePlus", true,
            WhisperNpuModelos.EstadoPacote(presente = true, verificado = true, versao = contrato.versao),
            WhisperNpuModelos.Rota.CPU,
        )
        val hibridoNoMenor = WhisperNpuModelos.admitir(
            modelo, "SM8550", "OnePlus", true,
            WhisperNpuModelos.EstadoPacote(presente = true, verificado = true, versao = contrato.versao),
            WhisperNpuModelos.Rota.NPU_CPU,
        )
        c.anotar("tiny-regras", mapOf(
            "cpu_explicita" to "${cpuExplicita.rota.id}/${cpuExplicita.motivo}",
            "hibrido_no_menor" to "${hibridoNoMenor.rota.id}/${hibridoNoMenor.motivo}",
        ))
        assertEquals(WhisperNpuModelos.Rota.CPU, cpuExplicita.rota)
        assertEquals(WhisperNpuModelos.Motivo.CPU_POR_ESCOLHA, cpuExplicita.motivo)
        assertEquals(WhisperNpuModelos.Motivo.ROTA_NAO_OFERECIDA, hibridoNoMenor.motivo)

        // Backup com SHA e mover para fora: a sessão exige o tiny SEM pacote.
        WhisperNpuFloatPacotes.reiniciarParaTeste()
        val raizModelo = WhisperNpuFloatPacotes.dirDoModelo(ctx, modelo)
        val backup = raizModelo?.let { File(it.parentFile, "${it.name}.bak-r134") }
        val shaBackup = if (raizModelo != null && raizModelo.exists()) shaDaArvore(raizModelo) else ""
        if (raizModelo != null && raizModelo.exists()) {
            backup?.let { if (it.exists()) it.deleteRecursively() }
            assertTrue("o backup do tiny tem de mover", raizModelo.renameTo(backup!!))
        }
        WhisperNpuFloatPacotes.reiniciarParaTeste()
        val inicial = WhisperNpuFloatPacotes.estado(ctx, modelo)
        c.anotar("tiny-estado-inicial", mapOf(
            "estado" to inicial.toString(),
            "backup_sha" to shaBackup.take(256),
            "hardware" to hardwareSalvo(),
        ))
        assertFalse("a sessão exige o tiny SEM pacote instalado", inicial is WhisperNpuFloatPacotes.Estado.Pronto)
        try {
            insumosOrt("whisper-tiny")
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
                // 1) AGORA NÃO: zero bytes no pacote e zero no cache.
                c.anotar("dialogo-aberto", mapOf("via" to dialogoDoNpu(device, cenario, modelo)))
                device.findObject(By.textContains("AGORA N"))?.click()
                device.waitForIdle()
                Thread.sleep(2_000)
                WhisperNpuFloatPacotes.reiniciarParaTeste()
                val depoisAgoraNao = WhisperNpuFloatPacotes.estado(ctx, modelo)
                c.anotar("tiny-agora-nao", mapOf(
                    "estado_depois" to depoisAgoraNao.toString(),
                    "cache_zip_bytes" to zipDeCache(contrato).let { if (it.isFile) it.length() else 0L },
                    "hardware_depois" to hardwareSalvo(),
                ))
                assertFalse("AGORA NÃO não pode instalar", depoisAgoraNao is WhisperNpuFloatPacotes.Estado.Pronto)

                // 2) BAIXAR e Cancelar ANTES do commit: progresso > 0 NO CACHE,
                // nada promovido, sem NPU gravada. Correção da R133: o botão do
                // diálogo de progresso não é observável como texto estável no
                // ColorOS, então o cancelamento é o Voltar do sistema (o diálogo
                // é cancelável e o toque vale como cancelamento antes do commit);
                // o polling do ZIP começa IMEDIATO, sem gate no botão.
                dialogoDoNpu(device, cenario, modelo)
                device.findObject(By.textContains("AIXAR"))?.click()
                var bytesNoCache = 0L
                var textoComProgresso = ""
                run {
                    val zip = zipDeCache(contrato)
                    val limite = System.currentTimeMillis() + 150_000
                    while (System.currentTimeMillis() < limite && bytesNoCache <= 0L) {
                        bytesNoCache = if (zip.isFile) zip.length() else 0L
                        if (bytesNoCache <= 0L) {
                            textoComProgresso = runCatching {
                                device.findObject(By.textContains("%"))?.text ?: ""
                            }.getOrDefault("")
                            if (textoComProgresso.contains(Regex("[1-9]"))) break
                            // Download já terminou sem rastro observável: sai para
                            // registrar o desfecho real em vez de cancelar às cegas.
                            WhisperNpuFloatPacotes.reiniciarParaTeste()
                            if (WhisperNpuFloatPacotes.estado(ctx, modelo)
                                is WhisperNpuFloatPacotes.Estado.Pronto
                            ) break
                        }
                        Thread.sleep(500)
                    }
                }
                if (bytesNoCache > 0L || textoComProgresso.contains(Regex("[1-9]"))) {
                    device.pressBack()
                    device.waitForIdle()
                    Thread.sleep(3_000)
                }
                WhisperNpuFloatPacotes.reiniciarParaTeste()
                val depoisDoCancelar = WhisperNpuFloatPacotes.estado(ctx, modelo)
                c.anotar("tiny-cancelar", mapOf(
                    "bytes_no_cache_antes_de_cancelar" to bytesNoCache,
                    "texto_com_progresso" to textoComProgresso,
                    "estado_depois" to depoisDoCancelar.toString(),
                    "promovido" to (depoisDoCancelar is WhisperNpuFloatPacotes.Estado.Pronto),
                ))
                assertTrue(
                    "o cancelamento tem de acontecer com progresso > 0 no cache ou no diálogo",
                    bytesNoCache > 0L || textoComProgresso.contains(Regex("[1-9]")),
                )
                assertFalse(
                    "cancelar antes do commit não promove",
                    depoisDoCancelar is WhisperNpuFloatPacotes.Estado.Pronto,
                )

                // 3) BAIXAR completo até Pronto verificado (URL pública, pela tela).
                dialogoDoNpu(device, cenario, modelo)
                device.findObject(By.textContains("AIXAR"))?.click()
                val desfecho = esperarPronto(modelo, 30 * 60 * 1000L)
                c.anotar("tiny-baixar-completo", mapOf(
                    "pronto" to (desfecho is WhisperNpuFloatPacotes.Estado.Pronto),
                    "estado" to desfecho.toString(),
                ))
                assertTrue("o download pela tela tem de chegar a Pronto", desfecho is WhisperNpuFloatPacotes.Estado.Pronto)

                // 4) um job NPU FP16 com o pacote recém-instalado.
                armar(WhisperSelectors.Hardware.NPU)
                guardarRotaNpu("whisper-tiny")
                val r = jobNpu(cenario, clipePinvado(), modelo, "tiny-npu-fp16")
                assertTrue("o job do tiny tem de pedir htp", r.pedidas.contains("htp"))
                assertTrue("o job do tiny tem de ter efetiva htp", r.efetivas.contains("htp"))
                val abertura = r.aberturas.firstOrNull { it.contains("rota=htp-float") }
                assertNotNull("o job do tiny tem de abrir rota=htp-float: ${r.aberturas}", abertura)
                assertTrue("o job do tiny tem de ter snapshot=ok: $abertura", abertura!!.contains("snapshot=ok"))
            }
        } finally {
            // Restaura o estado anterior da raiz de teste.
            if (backup != null && backup.exists() && raizModelo != null) {
                if (raizModelo.exists()) raizModelo.deleteRecursively()
                assertTrue("o backup do tiny tem de voltar", backup.renameTo(raizModelo))
                WhisperNpuFloatPacotes.reiniciarParaTeste()
                c.anotar("tiny-restaurado", mapOf(
                    "estado_final" to WhisperNpuFloatPacotes.estado(ctx, modelo).toString(),
                    "sha_final_igual_backup" to (shaDaArvore(raizModelo) == shaBackup),
                ))
            }
        }
    }

    private fun esperarPronto(modelo: String, limiteMs: Long): WhisperNpuFloatPacotes.Estado {
        val limite = System.currentTimeMillis() + limiteMs
        var estado = WhisperNpuFloatPacotes.estado(ctx, modelo)
        while (System.currentTimeMillis() < limite &&
            estado !is WhisperNpuFloatPacotes.Estado.Pronto
        ) {
            Thread.sleep(1_000)
            WhisperNpuFloatPacotes.reiniciarParaTeste()
            estado = WhisperNpuFloatPacotes.estado(ctx, modelo)
        }
        return estado
    }

    /**
     * Sessão 2 (`small`): move o pacote antes (backup SHA) e prova a instalação
     * pública completa REAL do `small` pela URL pública, com SHA do ZIP,
     * geração/verificação dos derivados `-i16` e `Pronto` → 1 job `NPU W8A16`
     * (`rota=htp-w8a16`, `snapshot=ok`).
     */
    @Test
    fun t03s2InstalacaoPublicaRealDoSmall() {
        val contrato = WhisperNpuModelos.SMALL
        val modelo = contrato.id
        WhisperNpuFloatPacotes.reiniciarParaTeste()
        val raizModelo = WhisperNpuFloatPacotes.dirDoModelo(ctx, modelo)
        val backup = raizModelo?.let { File(it.parentFile, "${it.name}.bak-r134") }
        val shaBackup = if (raizModelo != null && raizModelo.exists()) shaDaArvore(raizModelo) else ""
        if (raizModelo != null && raizModelo.exists()) {
            backup?.let { if (it.exists()) it.deleteRecursively() }
            assertTrue("o backup do small tem de mover", raizModelo.renameTo(backup!!))
        }
        WhisperNpuFloatPacotes.reiniciarParaTeste()
        c.anotar("small-estado-inicial", mapOf(
            "estado" to WhisperNpuFloatPacotes.estado(ctx, modelo).toString(),
            "backup_sha" to shaBackup.take(256),
        ))
        assertFalse(
            "a sessão exige o small SEM pacote instalado (download real)",
            WhisperNpuFloatPacotes.estado(ctx, modelo) is WhisperNpuFloatPacotes.Estado.Pronto,
        )
        insumosOrt("whisper-small")
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            val inicio = System.currentTimeMillis()
            var ultimoProgresso = 0L
            val desfecho = runCatching {
                WhisperNpuFloatInstalador.instalar(ctx, modelo) { p ->
                    ultimoProgresso = p.baixados
                }.getOrThrow()
            }
            val ms = System.currentTimeMillis() - inicio
            WhisperNpuFloatPacotes.reiniciarParaTeste()
            val estado = WhisperNpuFloatPacotes.estado(ctx, modelo)
            val pronto = estado as? WhisperNpuFloatPacotes.Estado.Pronto
            val derivados = pronto?.let {
                runCatching { WhisperNpuDerivados.prontos(it.dir, it.quantizado) }.getOrDefault(false)
            } ?: false
            c.anotar("instalacao-$modelo", mapOf(
                "resultado" to desfecho.fold({ "OK" }, { "FALHA" }),
                "ms" to ms,
                "bytes_finais" to ultimoProgresso,
                "zip_esperado" to contrato.zipBytes,
                "estado" to estado.toString(),
                "versao" to pronto?.versao,
                "derivados_prontos" to derivados,
                "erro" to (desfecho.exceptionOrNull()?.message ?: "-"),
            ))
            desfecho.getOrThrow()
            assertNotNull("$modelo tem de chegar a Pronto", pronto)
            // Download REAL: pacote de ~340 MB não baixa em menos de 10 s.
            assertTrue(
                "instalação pública real do small leva mais de 10 s (ms=$ms)",
                ms > 10_000,
            )
            assertTrue("$modelo: derivados -i16 conferidos", derivados)

            armar(WhisperSelectors.Hardware.NPU)
            guardarRotaNpu("whisper-small")
            val r = jobNpu(cenario, clipePinvado(), modelo, "small-npu-w8a16")
            assertTrue("o job do small tem de pedir htp", r.pedidas.contains("htp"))
            assertTrue("o job do small tem de ter efetiva htp", r.efetivas.contains("htp"))
            val abertura = r.aberturas.firstOrNull { it.contains("rota=htp-w8a16") }
            assertNotNull("o job do small tem de abrir rota=htp-w8a16: ${r.aberturas}", abertura)
            assertTrue("o job do small tem de ter snapshot=ok: $abertura", abertura!!.contains("snapshot=ok"))
            // O pacote recém-instalado FICA (é o anterior válido do S3).
            c.anotar("small-instalado-fica", mapOf("estado" to WhisperNpuFloatPacotes.estado(ctx, modelo).toString()))
        }
    }

    /**
     * Sessão 3 (rollback do `small`): (a) reinstalação explícita sobre anterior
     * válido com hashes antes/depois → `REVERTIDO`; (b) cenário
     * `REVERTIDO_FALHOU` com backup preservado em disco e caminho no diálogo.
     */
    @Test
    fun t03s3RollbackSmallComFalhaDepoisDoRename() {
        val modelo = WhisperNpuModelos.SMALL.id
        c.job("rollback-small") {
            ActivityScenario.launch(WhisperActivity::class.java).use {
                // Limpa o backup da S2 (o anterior válido agora é o instalado).
                WhisperNpuFloatPacotes.reiniciarParaTeste()
                val antes = WhisperNpuFloatPacotes.estado(ctx, modelo)
                val antesPronto = antes as? WhisperNpuFloatPacotes.Estado.Pronto
                assertNotNull("a sessão exige o small já instalado (anterior válido)", antesPronto)
                val hashAntes = shaDaArvore(antesPronto!!.dir)
                val desfecho = runCatching {
                    WhisperNpuFloatInstalador.instalar(ctx, modelo).getOrThrow()
                }
                WhisperNpuFloatPacotes.reiniciarParaTeste()
                val depois = WhisperNpuFloatPacotes.estado(ctx, modelo)
                val depoisPronto = depois as? WhisperNpuFloatPacotes.Estado.Pronto
                val hashDepois = depoisPronto?.let { shaDaArvore(it.dir) }.orEmpty()
                c.anotar("rollback-reinstalacao", mapOf(
                    "resultado" to desfecho.fold({ "OK" }, { "FALHA" }),
                    "arquivos_antes" to hashAntes.take(512),
                    "arquivos_depois" to hashDepois.take(512),
                    "erro" to (desfecho.exceptionOrNull()?.message ?: "-"),
                ))
                assertNotNull("a reinstalação tem de terminar em Pronto", depoisPronto)

                // (b) falha injetada DEPOIS do rename: só o pacote NOVO é
                // recusado; o ANTERIOR (restaurado do backup) verifica. B5: de
                // PROMOVENDO em diante o toque tardio não vira "cancelado" —
                // o desfecho REAL (o da promoção) vence a intenção.
                val raiz = File(ctx.cacheDir, "r134-rollback").apply { deleteRecursively(); mkdirs() }
                val destino = File(raiz, "3").apply { mkdirs(); File(this, "manifest.json").writeText("anterior") }
                val staging = File(raiz, "staging").apply { mkdirs(); File(this, "manifest.json").writeText("novo") }
                val backup = File(raiz, "3.bak")
                val hashDestinoAntes = c.sha256(File(destino, "manifest.json").readBytes())
                val disco = object : WhisperNpuPromocao.Disco {
                    override fun ehDiretorio(caminho: String) = File(caminho).isDirectory
                    override fun existe(caminho: String) = File(caminho).exists()
                    override fun renomear(de: String, para: String) = File(de).renameTo(File(para))
                    override fun apagar(caminho: String) = File(caminho).deleteRecursively()
                    override fun verificar(caminho: String): String? {
                        val manifesto = File(caminho, "manifest.json")
                        if (!manifesto.isFile) return "sem manifesto em $caminho"
                        return if (manifesto.readText() == "novo") "Invalido" else null
                    }
                }
                val promocao = WhisperNpuPromocao.promover(
                    staging.absolutePath, destino.absolutePath, backup.absolutePath, disco,
                )
                val decidido = WhisperNpuDialogoPromocao.decidir(
                    WhisperNpuDialogoPromocao.Fase.PROMOVENDO,
                    toqueDoUsuario = true,
                    desfecho = WhisperNpuDialogoPromocao.Fase.REVERTIDO,
                )
                val anteriorVoltou = File(destino, "manifest.json").isFile &&
                    File(destino, "manifest.json").readText() == "anterior"
                val hashDestinoDepois = File(destino, "manifest.json")
                    .takeIf { it.isFile }?.let { c.sha256(it.readBytes()) }.orEmpty()
                c.anotar("rollback-falha-injetada", mapOf(
                    "desfecho" to promocao.desfecho.name,
                    "detalhe" to promocao.detalhe,
                    "hash_destino_antes" to hashDestinoAntes,
                    "hash_destino_depois" to hashDestinoDepois,
                    "backup_preservado" to (promocao.backupPreservado ?: "-"),
                    "anterior_voltou" to anteriorVoltou,
                    "dialogo_oferece_cancelar" to decidido.ofereceCancelar,
                    "dialogo_rotulo_negativo" to (decidido.rotuloNegativo ?: "-"),
                ))
                assertEquals(
                    "falha após rename com anterior válido tem de REVERTER",
                    WhisperNpuPromocao.Desfecho.REVERTIDO, promocao.desfecho,
                )
                assertTrue("REVERTIDO tem de devolver o anterior ao destino", anteriorVoltou)
                assertEquals("hash do destino tem de ser o do anterior", hashDestinoAntes, hashDestinoDepois)
                assertFalse(
                    "depois do commit o diálogo não pode oferecer Cancelar",
                    decidido.ofereceCancelar,
                )

                // (c) REVERTIDO_FALHOU (B5+B6): o rename DE VOLTA falha (I/O);
                // o backup fica preservado em disco, o caminho dele vai para o
                // detalhe/diálogo e nada vira "cancelado".
                val raiz2 = File(ctx.cacheDir, "r134-rollback-falhou").apply { deleteRecursively(); mkdirs() }
                val destino2 = File(raiz2, "3").apply { mkdirs(); File(this, "manifest.json").writeText("anterior") }
                val staging2 = File(raiz2, "staging").apply { mkdirs(); File(this, "manifest.json").writeText("novo") }
                val backup2 = File(raiz2, "3.bak")
                val disco2 = object : WhisperNpuPromocao.Disco {
                    override fun ehDiretorio(caminho: String) = File(caminho).isDirectory
                    override fun existe(caminho: String) = File(caminho).exists()
                    override fun renomear(de: String, para: String): Boolean {
                        // Só a volta falha: o anterior está íntegro no backup.
                        if (de == backup2.absolutePath && para == destino2.absolutePath) return false
                        return File(de).renameTo(File(para))
                    }
                    override fun apagar(caminho: String) = File(caminho).deleteRecursively()
                    override fun verificar(caminho: String): String? {
                        val manifesto = File(caminho, "manifest.json")
                        if (!manifesto.isFile) return "sem manifesto em $caminho"
                        return if (manifesto.readText() == "novo") "Invalido" else null
                    }
                }
                val promocao2 = WhisperNpuPromocao.promover(
                    staging2.absolutePath, destino2.absolutePath, backup2.absolutePath, disco2,
                )
                val decidido2 = WhisperNpuDialogoPromocao.decidir(
                    WhisperNpuDialogoPromocao.Fase.PROMOVENDO,
                    toqueDoUsuario = true,
                    desfecho = WhisperNpuDialogoPromocao.Fase.REVERTIDO_FALHOU,
                )
                c.anotar("rollback-revertido-falhou", mapOf(
                    "desfecho" to promocao2.desfecho.name,
                    "detalhe" to promocao2.detalhe,
                    "backup_preservado" to (promocao2.backupPreservado ?: "-"),
                    "backup_existe_em_disco" to backup2.exists(),
                    "dialogo_oferece_cancelar" to decidido2.ofereceCancelar,
                    "dialogo_rotulo_negativo" to (decidido2.rotuloNegativo ?: "-"),
                    "dialogo_mostra_backup" to decidido2.mostraBackup,
                ))
                assertEquals(
                    "volta com falha tem de dar REVERTIDO_FALHOU",
                    WhisperNpuPromocao.Desfecho.REVERTIDO_FALHOU, promocao2.desfecho,
                )
                assertTrue("o backup tem de existir em disco", backup2.exists())
                assertTrue(
                    "o caminho do backup tem de ir para o detalhe/diálogo",
                    promocao2.detalhe.contains(backup2.absolutePath),
                )
                assertFalse("sem virar cancelado", decidido2.ofereceCancelar)
            }
        }
    }
}
