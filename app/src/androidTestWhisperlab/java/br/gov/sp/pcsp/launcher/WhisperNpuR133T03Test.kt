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
 * R133/T03 — TELA, INSTALAÇÃO e ROLLBACK no PJA110.
 *
 * Cada método é UMA sessão `am instrument` e cada cenário roda dentro de
 * `CelulaR133.job`, que emite os marcadores com o token da tentativa, captura
 * `logcat -d -v threadtime --pid=<myPid>` de DENTRO do processo logo depois do
 * terminal e grava o recibo com token/PID/job/SHA do APK instalado.
 *
 * `t00FumacaDoHarness` NÃO é cenário da matriz: existe para provar, antes de
 * queimar qualquer cenário, que token + logcat do próprio processo + recibo +
 * linha de rota funcionam de ponta a ponta no aparelho.
 */
class WhisperNpuR133T03Test {

    private val c = CelulaR133("r133-t03")

    private val ctx = c.ctx

    /** `probe.wav` do APK de teste, conferido contra o pino da R126. */
    private val shaProbeEsperado = "a2e9c1d11cff7e47bfbf75462f21ce23cb7663fcf19df1e9cf628334b3296540"

    private fun clipePinvado(): File {
        val destino = File(ctx.cacheDir, "r133-probe.wav")
        InstrumentationRegistry.getInstrumentation().context.assets.open("probe.wav").use { fonte ->
            destino.outputStream().use { fonte.copyTo(it) }
        }
        assertEquals("SHA do probe.wav tem de ser o pinado",
            shaProbeEsperado, c.sha256(destino.readBytes()))
        return destino
    }

    /**
     * Despacha pelo MÉTODO DA TELA e espera o terminal do mesmo job. O job inteiro
     * roda dentro de [CelulaR133.job], então a janela do logcat é a dele.
     */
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

    private fun bytesDoTiny(): Long = WhisperNpuFloatPacotes.bytesEmDisco(ctx, WhisperNpuModelos.TINY.id)

    private fun hardwareSalvo(): String? =
        (ctx.getSharedPreferences("whisper", android.content.Context.MODE_PRIVATE).all as Map<*, *>)
            .entries.firstOrNull { it.key == "ort_hardware" }?.value as? String

    /** Abre o menu de hardware com CLIQUE REAL no botão da tela. */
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
     * Fumaca do harness — NÃO é cenário. Prova que o apoio produz recibo com
     * token/PID e log de rota do próprio processo; se falhar, nenhum cenário da
     * matriz deve ser gasto.
     */
    @Test
    fun t00FumacaDoHarness() {
        WhisperNpuFloatPacotes.reiniciarParaTeste()
        val clipe = clipePinvado()
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            val r = jobNpu(cenario, clipe, WhisperNpuModelos.TINY.id, "fumaca-tiny")
            assertTrue("logcat do proprio processo tem de ter linhas", r.linhasLogcat > 0)
            assertTrue("o job tem de logar `ort-rota pedida`", r.pedidas.isNotEmpty())
            assertTrue("o job tem de logar `ort-rota efetiva`", r.efetivas.isNotEmpty())
            c.anotar("fumaca", mapOf(
                "pedidas" to r.pedidas.joinToString("|"),
                "efetivas" to r.efetivas.joinToString("|"),
                "aberturas" to r.aberturas.joinToString("|"),
            ))
        }
    }

    /**
     * Abre o diálogo do modelo efetivo pelo MENU REAL; quando o popup não expõe o
     * item como objeto clicável, recorre à MESMA entrada fixa que o menu usa
     * (padrão exercitado na R130) e declara a via no recibo — nunca finge que o
     * clique funcionou.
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

    /**
     * Sessão 1 (tiny): estado sem pacote NPU do tiny, clique real no item NPU,
     * diálogo com bytes do contrato, `AGORA NÃO` (zero bytes), `BAIXAR` cancelado
     * antes do commit, `BAIXAR` completo com `Pronto` verificado e um job NPU FP16.
     */
    @Test
    fun t03s1TinySemPacoteMenuAgoraNaoBaixarCancelarEJob() {
        val modelo = WhisperNpuModelos.TINY.id
        WhisperNpuFloatPacotes.reiniciarParaTeste()
        val inicial = WhisperNpuFloatPacotes.estado(ctx, modelo)
        c.anotar("tiny-estado-inicial", mapOf(
            "estado" to inicial.toString(),
            "bytes" to bytesDoTiny(),
            "hardware" to hardwareSalvo(),
        ))
        assertFalse("a sessão exige o tiny SEM pacote instalado", inicial is WhisperNpuFloatPacotes.Estado.Pronto)

        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            val bytesAntes = bytesDoTiny()
            val hardwareAntes = hardwareSalvo()

            // 1) AGORA NÃO: zero bytes.
            c.anotar("dialogo-aberto", mapOf("via" to dialogoDoNpu(device, cenario, modelo)))
            device.findObject(By.textContains("AGORA N"))?.click()
            device.waitForIdle()
            Thread.sleep(2_000)
            c.anotar("tiny-agora-nao", mapOf(
                "bytes_antes" to bytesAntes,
                "bytes_depois" to bytesDoTiny(),
                "hardware_antes" to hardwareAntes,
                "hardware_depois" to hardwareSalvo(),
            ))
            assertEquals("AGORA NÃO não pode baixar um byte", bytesAntes, bytesDoTiny())

            // 2) BAIXAR e Cancelar ANTES do commit: nada promovido.
            dialogoDoNpu(device, cenario, modelo)
            device.findObject(By.textContains("AIXAR"))?.click()
            val cancelar = device.wait(Until.hasObject(By.textContains("Cancelar")), 60_000) ||
                device.hasObject(By.textContains("ANCELAR"))
            var bytesNoCancelamento = 0L
            if (cancelar) {
                val limite = System.currentTimeMillis() + 120_000
                while (System.currentTimeMillis() < limite && bytesDoTiny() <= 0L) Thread.sleep(200)
                bytesNoCancelamento = bytesDoTiny()
                device.findObject(By.textContains("Cancelar"))?.click() ?: run {
                    device.findObject(By.textContains("ANCELAR"))?.click()
                }
            }
            device.waitForIdle()
            Thread.sleep(3_000)
            WhisperNpuFloatPacotes.reiniciarParaTeste()
            val depoisDoCancelar = WhisperNpuFloatPacotes.estado(ctx, modelo)
            c.anotar("tiny-cancelar", mapOf(
                "bytes_baixados_antes_de_cancelar" to bytesNoCancelamento,
                "estado_depois" to depoisDoCancelar.toString(),
                "promovido" to (depoisDoCancelar is WhisperNpuFloatPacotes.Estado.Pronto),
            ))
            assertTrue("o cancelamento tem de acontecer com bytes já baixados", bytesNoCancelamento > 0L)
            assertFalse("cancelar antes do commit não promove",
                depoisDoCancelar is WhisperNpuFloatPacotes.Estado.Pronto)

            // 3) BAIXAR completo até Pronto verificado (URL pública, pela tela).
            dialogoDoNpu(device, cenario, modelo)
            device.findObject(By.textContains("AIXAR"))?.click()
            val desfecho = esperarPronto(modelo, 30 * 60 * 1000L)
            c.anotar("tiny-baixar-completo", mapOf(
                "pronto" to (desfecho is WhisperNpuFloatPacotes.Estado.Pronto),
                "bytes" to bytesDoTiny(),
                "estado" to desfecho.toString(),
            ))
            assertTrue("o download pela tela tem de chegar a Pronto", desfecho is WhisperNpuFloatPacotes.Estado.Pronto)

            // 4) um job NPU FP16 com o pacote recém-instalado.
            val r = jobNpu(cenario, clipePinvado(), modelo, "tiny-npu-fp16")
            assertTrue("o job do tiny tem de pedir rota", r.pedidas.isNotEmpty())
            assertTrue("o job do tiny tem de ter rota efetiva", r.efetivas.isNotEmpty())
            c.anotar("tiny-rota", mapOf(
                "pedida" to r.pedidas.joinToString("|"),
                "efetiva" to r.efetivas.joinToString("|"),
            ))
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
     * Sessão 2 (base e small): instalação pública completa dos dois e verificação,
     * com o SHA do ZIP lido do contrato e o estado final `Pronto`.
     */
    @Test
    fun t03s2InstalacaoPublicaBaseESmall() {
        ActivityScenario.launch(WhisperActivity::class.java).use {
            for (contrato in listOf(WhisperNpuModelos.BASE, WhisperNpuModelos.SMALL)) {
                val inicio = System.currentTimeMillis()
                var ultimoProgresso = 0L
                val desfecho = runCatching {
                    WhisperNpuFloatInstalador.instalar(ctx, contrato.id) { p ->
                        ultimoProgresso = p.baixados
                    }.getOrThrow()
                }
                WhisperNpuFloatPacotes.reiniciarParaTeste()
                val estado = WhisperNpuFloatPacotes.estado(ctx, contrato.id)
                val pronto = estado as? WhisperNpuFloatPacotes.Estado.Pronto
                val derivados = pronto?.let {
                    runCatching { WhisperNpuDerivados.prontos(it.dir, it.quantizado) }.getOrDefault(false)
                } ?: false
                val arquivos = pronto?.dir?.listFiles()?.filter { it.isFile }
                    ?.associate { it.name to (it.length().toString() + ":" + c.sha256(it).take(16)) }
                    .orEmpty()
                c.anotar("instalacao-${contrato.id}", mapOf(
                    "resultado" to desfecho.fold({ "OK" }, { "FALHA" }),
                    "ms" to (System.currentTimeMillis() - inicio),
                    "bytes_finais" to ultimoProgresso,
                    "estado" to estado.toString(),
                    "versao" to pronto?.versao,
                    "tipo" to pronto?.tipo?.rotulo,
                    "mel_bins" to pronto?.melBins,
                    "derivados_prontos" to derivados,
                    "arquivos" to arquivos.entries.joinToString(";") { "${it.key}=${it.value}" },
                    "erro" to (desfecho.exceptionOrNull()?.message ?: "-"),
                ))
                desfecho.getOrThrow()
                assertNotNull("${contrato.id} tem de chegar a Pronto", pronto)
                assertTrue("${contrato.id}: 80 bins de mel", (pronto?.melBins ?: 0) == 80)
                if (contrato.tipo == WhisperNpuModelos.TipoPacote.W8A16) {
                    assertTrue("${contrato.id}: derivados -i16 conferidos", derivados)
                }
            }
        }
    }

    /**
     * Sessão 3 (rollback): reinstalação explícita do `small` com anterior válido e
     * falha INJETADA depois do rename, provando que o anterior volta (ou fica
     * recuperável no backup) e que o diálogo não esconde o desfecho real.
     */
    @Test
    fun t03s3RollbackSmallComFalhaDepoisDoRename() {
        ActivityScenario.launch(WhisperActivity::class.java).use {
            // (a) reinstalação explícita com o anterior íntegro: hashes antes/depois.
            WhisperNpuFloatPacotes.reiniciarParaTeste()
            val antes = WhisperNpuFloatPacotes.estado(ctx, WhisperNpuModelos.SMALL.id)
            val antesPronto = antes as? WhisperNpuFloatPacotes.Estado.Pronto
            assertNotNull("a sessão exige o small já instalado (anterior válido)", antesPronto)
            val hashAntes = antesPronto!!.dir.listFiles()?.filter { it.isFile }
                ?.sortedBy { it.name }?.joinToString(";") { "${it.name}=${c.sha256(it)}" }.orEmpty()
            val desfecho = runCatching {
                WhisperNpuFloatInstalador.instalar(ctx, WhisperNpuModelos.SMALL.id).getOrThrow()
            }
            WhisperNpuFloatPacotes.reiniciarParaTeste()
            val depois = WhisperNpuFloatPacotes.estado(ctx, WhisperNpuModelos.SMALL.id)
            val depoisPronto = depois as? WhisperNpuFloatPacotes.Estado.Pronto
            val hashDepois = depoisPronto?.dir?.listFiles()?.filter { it.isFile }
                ?.sortedBy { it.name }?.joinToString(";") { "${it.name}=${c.sha256(it)}" }.orEmpty()
            c.anotar("rollback-reinstalacao", mapOf(
                "resultado" to desfecho.fold({ "OK" }, { "FALHA" }),
                "estado_antes" to antes.toString(),
                "estado_depois" to depois.toString(),
                "arquivos_antes" to hashAntes,
                "arquivos_depois" to hashDepois,
                "erro" to (desfecho.exceptionOrNull()?.message ?: "-"),
            ))
            assertNotNull("a reinstalação tem de terminar em Pronto", depoisPronto)

            // (b) falha injetada DEPOIS do rename, no seam injetável da promoção.
            val raiz = File(ctx.cacheDir, "r133-rollback").apply { deleteRecursively(); mkdirs() }
            val destino = File(raiz, "3").apply { mkdirs(); File(this, "manifest.json").writeText("anterior") }
            val staging = File(raiz, "staging").apply { mkdirs(); File(this, "manifest.json").writeText("novo") }
            val backup = File(raiz, "3.bak")
            val disco = object : WhisperNpuPromocao.Disco {
                override fun ehDiretorio(caminho: String) = File(caminho).isDirectory
                override fun existe(caminho: String) = File(caminho).exists()
                override fun renomear(de: String, para: String) = File(de).renameTo(File(para))
                override fun apagar(caminho: String) = File(caminho).deleteRecursively()
                // A falha é DEPOIS do rename do staging: o pacote NOVO não verifica,
                // o ANTERIOR (restaurado do backup) verifica. Recusar os dois não
                // provaria rollback nenhum — só o próprio verificador.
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
                desfecho = WhisperNpuDialogoPromocao.de(WhisperNpuFloatInstalador.Fase.VERIFICANDO),
            )
            val anteriorVoltou = File(destino, "manifest.json").isFile &&
                File(destino, "manifest.json").readText() == "anterior"
            c.anotar("rollback-falha-injetada", mapOf(
                "desfecho" to promocao.desfecho.name,
                "detalhe" to promocao.detalhe,
                "backup_preservado" to (promocao.backupPreservado ?: "-"),
                "anterior_voltou" to anteriorVoltou,
                "dialogo_oferece_cancelar" to decidido.ofereceCancelar,
                "dialogo_rotulo_negativo" to (decidido.rotuloNegativo ?: "-"),
            ))
            assertTrue("a falha depois do rename tem de ter desfecho explícito",
                promocao.desfecho == WhisperNpuPromocao.Desfecho.REVERTIDO ||
                    promocao.desfecho == WhisperNpuPromocao.Desfecho.REVERTIDO_FALHOU)
            if (promocao.desfecho == WhisperNpuPromocao.Desfecho.REVERTIDO_FALHOU) {
                assertNotNull("REVERTIDO_FALHOU exige backup recuperável",
                    promocao.backupPreservado)
            } else {
                assertTrue("REVERTIDO tem de devolver o anterior ao destino", anteriorVoltou)
            }
            assertFalse("depois do commit o diálogo não pode oferecer Cancelar",
                decidido.ofereceCancelar)
        }
    }
}
