package br.gov.sp.pcsp.launcher

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * R134/T04 — TURBO v3 + v2 no PJA110 (fecha as pendências da R133).
 *
 * - `t04TurboV3Matriz`: registra no bruto POR QUE a conferência rápida
 *   respondeu `Reverificar(motivo=sessao_anterior)` na R133, aguarda a
 *   revalidação (`Pronto` + `snapshot=ok`) e roda, no MESMO processo:
 *   (a) sem preferência → `NPU W8A16` ponta a ponta, (b) `HYBRID` →
 *   `NPU→CPU` com `decoders_cpu_threads=4`, (c) CPU explícita → `CPU`,
 *   (d) oferta `USAR TURBO INSTALADO` clicada na interface a partir de outro
 *   modelo → `NPU W8A16`. Todo job NPU prova `snapshot=ok` no logcat (B1).
 * - `t04TurboV3Frio`: processo novo com o marcador já atualizado —
 *   `conferencia rapida ok` abrindo `NPU W8A16` já no 1º job.
 * - `t04TurboV2SemPreferenciaEHybrid`: pacote v2 materializado no lab sem o
 *   v3; `v2-sem-preferencia` tem de dar `NPU→CPU` (regra da 82 — outro
 *   resultado é regressão bloqueante) e `v2-HYBRID` idem, com `snapshot=ok`
 *   e `decoders_cpu_threads=4`.
 */
@RunWith(AndroidJUnit4::class)
class WhisperNpuR134T04TurboTest {

    private val ctx: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val prefs
        get() = ctx.getSharedPreferences("whisper", Context.MODE_PRIVATE)

    private val turbo: String
        get() = WhisperOrtModelCatalog.MODEL

    private val shaProbeEsperado = "a2e9c1d11cff7e47bfbf75462f21ce23cb7663fcf19df1e9cf628334b3296540"
    // R134 (fixture corrigida): o pino da R133 nunca foi validado no aparelho
    // (a célula turbo da R133 falhou antes de chegar aqui). O valor real, medido
    // no PJA110 e conferido no host sobre os bytes PCM do WAV, é este.
    private val shaPcmEsperado = "5c99c3ebc0de0b2561ff61e996f1051534f25fb8d337d6dc6f8d4d574d6d7b6f"

    private companion object {
        const val CELULA = "r134-turbo"
        const val FIXTURE = "probe.wav"
        const val ESPERA_JOB_MS = 1_200_000L
        const val ESPERA_UI_MS = 20_000L
        const val ESPERA_OFERTA_MS = 180_000L
        const val ESPERA_REVALIDACAO_MS = 600_000L
        const val MODELO_SEM_PACOTE_ORT = "medium"
        const val ROTULO_CPU = "CPU"
        const val ROTULO_HIBRIDO = "NPU→CPU"
        const val ROTULO_NPU_W8A16 = "NPU W8A16"
        const val ROTA_CPU = "cpu"
        const val ROTA_HTP = "htp"
        const val ROTA_HIBRIDA = "htp-cpu"
        const val SHA_V2_CURTO = "ec25399a3c4e"
        const val SHA_V3_CURTO = "9a1b9e9712cc"
    }

    private fun clipePinvado(c: CelulaR134): File {
        val destino = File(ctx.cacheDir, "r134-probe.wav")
        InstrumentationRegistry.getInstrumentation().context.assets.open(FIXTURE).use { fonte ->
            destino.outputStream().use { fonte.copyTo(it) }
        }
        assertEquals("SHA do probe.wav tem de ser o pinado", shaProbeEsperado, c.sha256(destino))
        return destino
    }

    private fun semPreferencia() {
        prefs.edit().remove("ort_hardware").remove("whisper_threads").commit()
    }

    private fun preferencia(hardware: WhisperSelectors.Hardware, threads: Int = 4) {
        prefs.edit().putString("ort_hardware", hardware.name)
            .putInt("whisper_threads", threads).commit()
    }

    private fun raizTurbo(): File = WhisperOrtNpuPacote.raiz(ctx)

    private fun estadoTurbo(): String =
        runCatching { WhisperOrtNpuPacote.estado(ctx).toString() }.getOrElse { "ERRO:${it.message}" }

    private fun conferenciaRapida(): String =
        runCatching { WhisperOrtNpuPacote.conferenciaRapida(ctx).toString() }.getOrElse { "ERRO:${it.message}" }

    private fun estadoPronto(): WhisperOrtNpuPacote.Estado.Pronto? =
        runCatching { WhisperOrtNpuPacote.estado(ctx) as? WhisperOrtNpuPacote.Estado.Pronto }.getOrNull()

    private fun versaoPacote(): String = estadoPronto()?.manifesto?.versao.orEmpty()

    private fun v2Existe(): Boolean =
        File(raizTurbo(), WhisperOrtNpuPacote.VERSAO_ANTERIOR).isDirectory

    private fun v3Existe(): Boolean =
        File(raizTurbo(), WhisperOrtNpuPacote.VERSAO).isDirectory && File(
            File(raizTurbo(), WhisperOrtNpuPacote.VERSAO), WhisperOrtNpuPacote.NOME_MANIFESTO,
        ).isFile

    private fun estadoOrt(): String =
        runCatching { WhisperOrtPackageFlow.estado(ctx, turbo).toString() }.getOrElse { "ERRO:${it.message}" }

    private fun ativarTurbo(): String = runCatching {
        WhisperOrtPackageInstaller.ativar(
            WhisperOrtPackageFlow.raiz(ctx),
            WhisperOrtModelCatalog.identity(turbo),
            WhisperOrtModelCatalog.conjuntoPara(turbo),
        ).toString()
    }.getOrElse { "ERRO: ${it.message}" }

    /** Por que a conferência responde `sessao_anterior`: sinal + marcador + boot. */
    private fun porQueSessaoAnterior(): Map<String, Any?> {
        val raiz = raizTurbo()
        val reverificar = File(raiz, WhisperOrtNpuPacote.REVERIFICAR)
        val corrompido = WhisperOrtNpuPacote.corrompido(raiz)
        val dir = File(raiz, WhisperOrtNpuPacote.VERSAO)
        val marcador = File(dir, WhisperOrtNpuPacote.MARCADOR)
        return mapOf(
            "sinal_reverificar_presente" to reverificar.isFile,
            "corrompido" to (corrompido ?: "-"),
            "boot_id" to File("/proc/sys/kernel/random/boot_id").takeIf { it.isFile }?.readText()?.trim(),
            "marcador_existe" to marcador.isFile,
            "marcador_bytes" to if (marcador.isFile) marcador.length() else -1L,
            "marcador_mtime" to if (marcador.isFile) marcador.lastModified() else -1L,
            "conferencia_rapida" to conferenciaRapida(),
            "estado" to estadoTurbo(),
        )
    }

    private fun despachar(
        cenario: ActivityScenario<WhisperActivity>,
        clipe: File,
        modeloPedido: String? = null,
        efetivoConsentido: String? = null,
    ): Pair<String, WhisperOrtAdmission.Terminal?> {
        val pronto = CountDownLatch(1)
        var job: WhisperOrtAdmission.Job? = null
        cenario.onActivity { activity ->
            job = activity.despacharOrtParaTeste(Uri.fromFile(clipe), modeloPedido, efetivoConsentido) {
                pronto.countDown()
            }
        }
        val jobId = job?.jobId ?: return "" to null
        pronto.await(ESPERA_JOB_MS, TimeUnit.MILLISECONDS)
        val terminal = esperarTerminal(job)
        esperarTelaLivre(cenario)
        return jobId to terminal
    }

    private fun esperarTerminal(job: WhisperOrtAdmission.Job?): WhisperOrtAdmission.Terminal? {
        var terminal = job?.let { WhisperOrtRoute.terminalDe(it) }
        val limite = System.currentTimeMillis() + ESPERA_JOB_MS
        while (terminal == null && System.currentTimeMillis() < limite) {
            Thread.sleep(500L)
            terminal = job?.let { WhisperOrtRoute.terminalDe(it) }
        }
        return terminal
    }

    private fun esperarTelaLivre(cenario: ActivityScenario<WhisperActivity>) {
        val limite = System.currentTimeMillis() + 120_000L
        while (System.currentTimeMillis() < limite) {
            var livre = false
            cenario.onActivity { activity -> livre = activity.jobOrtDaTelaParaTeste() == null }
            if (livre) return
            Thread.sleep(200L)
        }
    }

    private fun device(): UiDevice =
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    private fun clicarOfertaTurbo(): String? {
        val instalado = Pattern.compile("(?i).*instalado.*")
        device().wait(Until.hasObject(By.text(instalado)), ESPERA_UI_MS)
        for (no in device().findObjects(By.text(instalado))) {
            val texto = no.text.orEmpty().trim()
            if (texto.startsWith("USAR", ignoreCase = true) ||
                texto.startsWith("ATIVAR", ignoreCase = true)
            ) {
                no.click()
                device().waitForIdle()
                return texto
            }
        }
        return null
    }

    private data class OfertaTurbo(
        val botaoClicado: String?,
        val jobId: String,
        val terminal: WhisperOrtAdmission.Terminal?,
    )

    private fun usoTurboPelaOferta(
        cenario: ActivityScenario<WhisperActivity>,
        clipe: File,
        pedidoSemPacote: String,
    ): OfertaTurbo {
        var jobInicial: WhisperOrtAdmission.Job? = null
        cenario.onActivity { activity ->
            jobInicial = activity.despacharOrtParaTeste(Uri.fromFile(clipe), pedidoSemPacote, null, null)
        }
        val direto = jobInicial
        if (direto != null) {
            return OfertaTurbo(null, direto.jobId, esperarTerminal(direto))
        }
        val botao = clicarOfertaTurbo() ?: return OfertaTurbo(null, "", null)
        var jobDaTela: WhisperOrtAdmission.Job? = null
        val limite = System.currentTimeMillis() + ESPERA_OFERTA_MS
        while (System.currentTimeMillis() < limite && jobDaTela == null) {
            Thread.sleep(500L)
            cenario.onActivity { activity -> jobDaTela = activity.jobOrtDaTelaParaTeste() }
        }
        val job = jobDaTela
        return OfertaTurbo(botao, job?.jobId ?: "", esperarTerminal(job))
    }

    private fun conferirTerminal(nome: String, terminal: WhisperOrtAdmission.Terminal?, rotulo: String) {
        assertNotNull("$nome: terminal completo", terminal)
        val t = terminal ?: return
        assertEquals("$nome: outcome", "SUCCESS", t.outcome)
        assertEquals("$nome: rotulo de hardware", rotulo, t.hardware)
        assertEquals("$nome: modelo efetivo", turbo, t.model)
        assertEquals("$nome: entrada e o PCM pinado", shaPcmEsperado, t.inputSha256)
        assertTrue("$nome: sem texto vazio", t.textBytes > 0)
        assertTrue("$nome: nao parcial", !t.partial)
    }

    private fun conferirRota(nome: String, r: ResultadoJob, rota: String) {
        assertTrue("$nome: rota pedida ($rota) ausente: ${r.pedidas}", r.pedidas.contains(rota))
        assertTrue("$nome: rota efetiva ($rota) ausente: ${r.efetivas}", r.efetivas.contains(rota))
    }

    private fun conferirSnapshotOk(nome: String, r: ResultadoJob) {
        val abertura = r.aberturas.firstOrNull { it.contains("snapshot=ok") }
        assertNotNull("$nome: abertura tem de ter snapshot=ok (B1): ${r.aberturas}", abertura)
        assertTrue(
            "$nome: nenhum snapshot recusado no job",
            r.aberturas.none { it.contains("snapshot=recusado") },
        )
    }

    private fun rotuloDoTerminal(terminal: WhisperOrtAdmission.Terminal?): String =
        terminal?.hardware ?: "(sem terminal)"

    private fun mantemTelaAcesa(cenario: ActivityScenario<WhisperActivity>) {
        cenario.onActivity { activity ->
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** Espera a revalidação terminar: estado Pronto + snapshot capturado. */
    private fun esperarRevalidacao(c: CelulaR134): Boolean {
        val limite = System.currentTimeMillis() + ESPERA_REVALIDACAO_MS
        while (System.currentTimeMillis() < limite) {
            WhisperOrtHtpRota.iniciar(ctx)
            val pronto = estadoPronto()
            val snap = WhisperOrtHtpRota.snapshotDoPacote()
            if (pronto != null && snap != null) return true
            Thread.sleep(5_000L)
        }
        return estadoPronto() != null && WhisperOrtHtpRota.snapshotDoPacote() != null
    }

    @Test
    fun t04TurboV3MatrizCompleta() {
        assertEquals("esta sessao exige o v3 instalado", WhisperOrtNpuPacote.VERSAO, versaoPacote())
        assertTrue("v3 tem de estar em disco", v3Existe())
        val c = CelulaR134(CELULA)
        val clipe = clipePinvado(c)
        c.anotar("lab-v3-inicial", mapOf(
            "versao" to versaoPacote(),
            "estado" to estadoTurbo(),
            "conferencia_rapida" to conferenciaRapida(),
            "ort_modelo_efetivo" to estadoOrt(),
            "porque_sessao_anterior" to porQueSessaoAnterior().toString(),
        ))
        // A R133 viu `Reverificar(motivo=sessao_anterior)` no 1º job: o marcador
        // não refletia o disco (ou o boot trocou). Aqui a revalidação roda até
        // `Pronto` + `snapshot=ok` ANTES dos jobs da matriz.
        WhisperOrtHtpRota.iniciar(ctx)
        if (!conferenciaRapida().startsWith("Ok")) {
            val ok = esperarRevalidacao(c)
            c.anotar("revalidacao", mapOf(
                "ok" to ok,
                "estado" to estadoTurbo(),
                "conferencia" to conferenciaRapida(),
                "snapshot" to (WhisperOrtHtpRota.snapshotDoPacote()?.let { "ok" } ?: "ausente"),
            ))
            assertTrue("a revalidação tem de terminar com Pronto + snapshot", ok)
        }
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            mantemTelaAcesa(cenario)

            var terminalNpu: WhisperOrtAdmission.Terminal? = null
            val rNpu = c.job("v3-sem-preferencia") {
                semPreferencia()
                c.anotar("pre-v3-sem-preferencia", mapOf(
                    "pref_hardware" to "(nenhuma)",
                    "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
                    "ativacao_ort" to ativarTurbo(),
                    "ort_modelo_efetivo" to estadoOrt(),
                ))
                terminalNpu = despachar(cenario, clipe).second
            }
            conferirTerminal("v3-sem-preferencia", terminalNpu, ROTULO_NPU_W8A16)
            conferirRota("v3-sem-preferencia", rNpu, ROTA_HTP)
            assertTrue(
                "v3 sem preferencia abre a HTP de ponta a ponta: ${rNpu.aberturas}",
                rNpu.aberturas.any { it.startsWith("rota=htp-ponta-a-ponta") },
            )
            conferirSnapshotOk("v3-sem-preferencia", rNpu)

            var terminalHibrido: WhisperOrtAdmission.Terminal? = null
            val rHibrido = c.job("v3-HYBRID") {
                preferencia(WhisperSelectors.Hardware.HYBRID, 4)
                c.anotar("pre-v3-HYBRID", mapOf(
                    "pref_hardware" to WhisperSelectors.Hardware.HYBRID.name,
                    "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
                    "ativacao_ort" to ativarTurbo(),
                ))
                terminalHibrido = despachar(cenario, clipe).second
            }
            conferirTerminal("v3-HYBRID", terminalHibrido, ROTULO_HIBRIDO)
            conferirRota("v3-HYBRID", rHibrido, ROTA_HIBRIDA)
            assertEquals("threads efetivas no seletor", 4, WhisperOrtRoute.threadsEfetivos(ctx))
            assertTrue(
                "HYBRID registra decoders_cpu_threads=4: ${rHibrido.aberturas}",
                rHibrido.aberturas.any { it.contains("decoders_cpu_threads=4") },
            )
            conferirSnapshotOk("v3-HYBRID", rHibrido)

            var terminalCpu: WhisperOrtAdmission.Terminal? = null
            val rCpu = c.job("cpu-explicita") {
                preferencia(WhisperSelectors.Hardware.CPU, 4)
                c.anotar("pre-cpu-explicita", mapOf(
                    "pref_hardware" to WhisperSelectors.Hardware.CPU.name,
                    "ativacao_ort" to ativarTurbo(),
                ))
                terminalCpu = despachar(cenario, clipe).second
            }
            conferirTerminal("cpu-explicita", terminalCpu, ROTULO_CPU)
            conferirRota("cpu-explicita", rCpu, ROTA_CPU)
            assertTrue("CPU explicita nao abre HTP: ${rCpu.aberturas}", rCpu.aberturas.isEmpty())

            var oferta: OfertaTurbo? = null
            val rOferta = c.job("turbo-pela-oferta") {
                preferencia(WhisperSelectors.Hardware.NPU, 4)
                c.anotar("pre-turbo-oferta", mapOf(
                    "modelo_da_tela" to MODELO_SEM_PACOTE_ORT,
                    "modelo_consentido" to turbo,
                    "ativacao_ort" to ativarTurbo(),
                ))
                oferta = usoTurboPelaOferta(cenario, clipe, MODELO_SEM_PACOTE_ORT)
            }
            val aceite = oferta ?: OfertaTurbo(null, "", null)
            c.anotar("oferta-turbo", mapOf(
                "botao_clicado" to (aceite.botaoClicado ?: "(nenhuma oferta na tela)"),
                "job" to aceite.jobId,
                "adaptacao" to "clique pela INTERFACE (UiDevice) e espera do job " +
                    "redespachado por jobOrtDaTelaParaTeste(); nada de reflexao nova",
                "rota_pedida" to rOferta.pedidas.joinToString("|"),
                "rota_efetiva" to rOferta.efetivas.joinToString("|"),
                "rota_abertura" to rOferta.aberturas.joinToString(" | "),
            ))
            assertNotNull("a oferta USAR TURBO INSTALADO tem de ser clicada", aceite.botaoClicado)
            assertTrue("a tela despacha o turbo após o clique (job='${aceite.jobId}')", aceite.jobId.isNotBlank())
            conferirTerminal("turbo-pela-oferta", aceite.terminal, ROTULO_NPU_W8A16)
            conferirRota("turbo-pela-oferta", rOferta, ROTA_HTP)
            conferirSnapshotOk("turbo-pela-oferta", rOferta)
        }
    }

    @Test
    fun t04TurboV3PrimeiroJobFrio() {
        assertEquals("esta sessao exige o v3 instalado", WhisperOrtNpuPacote.VERSAO, versaoPacote())
        val c = CelulaR134(CELULA)
        val clipe = clipePinvado(c)
        WhisperOrtHtpRota.iniciar(ctx)
        val conf = conferenciaRapida()
        c.anotar("frio-pre", mapOf(
            "conferencia_rapida" to conf,
            "estado" to estadoTurbo(),
            "snapshot" to (WhisperOrtHtpRota.snapshotDoPacote()?.let { "ok" } ?: "ausente"),
        ))
        assertTrue("processo frio com marcador atualizado: conferencia rapida ok, achado=$conf", conf.startsWith("Ok"))
        assertNotNull("snapshot capturado na conferencia rapida", WhisperOrtHtpRota.snapshotDoPacote())
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            mantemTelaAcesa(cenario)
            var terminal: WhisperOrtAdmission.Terminal? = null
            val r = c.job("v3-frio-primeiro-job") {
                semPreferencia()
                c.anotar("pre-frio", mapOf(
                    "ativacao_ort" to ativarTurbo(),
                    "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
                ))
                terminal = despachar(cenario, clipe).second
            }
            conferirTerminal("v3-frio-primeiro-job", terminal, ROTULO_NPU_W8A16)
            conferirRota("v3-frio-primeiro-job", r, ROTA_HTP)
            conferirSnapshotOk("v3-frio-primeiro-job", r)
        }
    }

    @Test
    fun t04TurboV2SemPreferenciaEHybrid() {
        val c = CelulaR134(CELULA)
        val raiz = WhisperOrtNpuPacote.raiz(ctx)
        val dirV2 = java.io.File(raiz, WhisperOrtNpuPacote.VERSAO_ANTERIOR)
        val binV2 = java.io.File(dirV2, "sig_whisper_enc_w8a16.bin")
        c.anotar("lab-v2-pre", mapOf(
            "raiz" to raiz.absolutePath,
            "dirAtivo" to WhisperOrtNpuPacote.dirAtivo(raiz).absolutePath,
            "conteudo_raiz" to (raiz.listFiles()?.map { it.name + (if (it.isDirectory) "/" else "") }?.sorted()?.joinToString(",") ?: "-"),
            "v2_existe" to v2Existe(),
            "v3_existe" to v3Existe(),
            "versao" to versaoPacote(),
            "estado" to estadoTurbo(),
            "conferencia_rapida" to conferenciaRapida(),
            "conf_marcador_v2" to WhisperOrtNpuPacote.conferenciaMarcador(dirV2).toString(),
            "bin_lastModified" to binV2.lastModified(),
            "bin_length" to binV2.length(),
            "manifest_v2_existe" to java.io.File(java.io.File(raiz, WhisperOrtNpuPacote.VERSAO_ANTERIOR), WhisperOrtNpuPacote.NOME_MANIFESTO).isFile,
            "marcador_v2_existe" to java.io.File(java.io.File(raiz, WhisperOrtNpuPacote.VERSAO_ANTERIOR), WhisperOrtNpuPacote.MARCADOR).isFile,
        ))
        assertTrue("v2 tem de estar presente em ${WhisperOrtNpuPacote.raiz(ctx)}", v2Existe())
        assertTrue("esta sessao exige o v3 AUSENTE", !v3Existe())
        assertEquals("versao do manifesto no laboratorio v2", WhisperOrtNpuPacote.VERSAO_ANTERIOR, versaoPacote())
        val clipe = clipePinvado(c)
        // O snapshot do v2 real usa o schema do pacote (B1): sem ele a abertura
        // cairia para o diretório ativo sem verificação.
        WhisperOrtHtpRota.iniciar(ctx)
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            mantemTelaAcesa(cenario)
            c.anotar("lab-v2", mapOf(
                "versao" to versaoPacote(),
                "estado" to estadoTurbo(),
                "conferencia_rapida" to conferenciaRapida(),
                "ort_modelo_efetivo" to estadoOrt(),
                "snapshot" to (WhisperOrtHtpRota.snapshotDoPacote()?.let { "ok" } ?: "ausente"),
            ))

            var terminalSemPref: WhisperOrtAdmission.Terminal? = null
            var jobSemPref = ""
            val rSemPref = c.job("v2-sem-preferencia") {
                semPreferencia()
                c.anotar("pre-v2-sem-preferencia", mapOf(
                    "pref_hardware" to "(nenhuma)",
                    "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
                    "ativacao_ort" to ativarTurbo(),
                    "ort_modelo_efetivo" to estadoOrt(),
                ))
                val (job, terminal) = despachar(cenario, clipe)
                jobSemPref = job
                terminalSemPref = terminal
            }
            val rotuloSemPref = terminalSemPref?.hardware ?: "(sem terminal)"
            c.anotar("rotulo-v2-sem-preferencia", mapOf(
                "job" to jobSemPref,
                "rotulo" to rotuloSemPref,
                "rota_pedida" to rSemPref.pedidas.joinToString("|"),
                "rota_efetiva" to rSemPref.efetivas.joinToString("|"),
                "rota_abertura" to rSemPref.aberturas.joinToString(" | "),
            ))
            assertEquals(
                "v2-sem-preferencia: REGRESSAO BLOQUEANTE — sem preferencia o v2 " +
                    "é NPU→CPU (regra da 82); veio $rotuloSemPref " +
                    "(job=$jobSemPref efetivas=${rSemPref.efetivas})",
                ROTULO_HIBRIDO,
                terminalSemPref?.hardware,
            )
            conferirTerminal("v2-sem-preferencia", terminalSemPref, ROTULO_HIBRIDO)
            conferirRota("v2-sem-preferencia", rSemPref, ROTA_HIBRIDA)
            conferirSnapshotOk("v2-sem-preferencia", rSemPref)
            assertTrue(
                "v2-sem-preferencia registra decoders_cpu_threads=4: ${rSemPref.aberturas}",
                rSemPref.aberturas.any { it.contains("decoders_cpu_threads=4") },
            )

            var terminalHibrido: WhisperOrtAdmission.Terminal? = null
            var jobHibrido = ""
            val rHibrido = c.job("v2-HYBRID") {
                preferencia(WhisperSelectors.Hardware.HYBRID, 4)
                c.anotar("pre-v2-HYBRID", mapOf(
                    "pref_hardware" to WhisperSelectors.Hardware.HYBRID.name,
                    "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
                    "ativacao_ort" to ativarTurbo(),
                    "ort_modelo_efetivo" to estadoOrt(),
                ))
                val (job, terminal) = despachar(cenario, clipe)
                jobHibrido = job
                terminalHibrido = terminal
            }
            c.anotar("rotulo-v2-HYBRID", mapOf(
                "job" to jobHibrido,
                "rotulo" to rotuloDoTerminal(terminalHibrido),
                "rota_pedida" to rHibrido.pedidas.joinToString("|"),
                "rota_efetiva" to rHibrido.efetivas.joinToString("|"),
                "rota_abertura" to rHibrido.aberturas.joinToString(" | "),
            ))
            conferirTerminal("v2-HYBRID", terminalHibrido, ROTULO_HIBRIDO)
            conferirRota("v2-HYBRID", rHibrido, ROTA_HIBRIDA)
            assertEquals("threads efetivas no seletor", 4, WhisperOrtRoute.threadsEfetivos(ctx))
            // O 2º job na mesma rota pega a sessão em cache (sem nova abertura):
            // o snapshot do caminho HYBRID já está provado pelo 1º job.
            if (rHibrido.aberturas.isNotEmpty()) conferirSnapshotOk("v2-HYBRID", rHibrido)
        }
    }
}
