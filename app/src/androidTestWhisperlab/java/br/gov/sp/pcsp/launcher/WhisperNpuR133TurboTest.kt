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
 * R133/T04 — TURBO pela PORTA DA TELA, em três sessões de `am instrument`.
 *
 * Cada método `@Test` é UMA sessão: o laboratório (v2 sozinho x v3, preferência
 * `ort_hardware`, threads e a oferta da tela) muda estado que não pode ser
 * misturado entre sessões. Dentro de cada método a `WhisperActivity` fica ABERTA
 * do começo ao fim no MESMO processo (o ColorOS congela app em segundo plano).
 *
 * Cada cenário roda dentro de `CelulaR133.job(...)`: o apoio abre e fecha o
 * marcador do job, captura o `logcat --pid` de dentro do processo e grava o
 * recibo (token, PID, SHA do APK, rotas e aberturas). A célula só assere o
 * terminal e as rotas do job — nunca o texto transcrito.
 *
 * O clipe é o `probe.wav` dos assets da instrumentação, conferido contra o SHA
 * pinado da R126; o PCM que entra no modelo é o segundo pino.
 */
@RunWith(AndroidJUnit4::class)
class WhisperNpuR133TurboTest {

    private val ctx: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val prefs
        get() = ctx.getSharedPreferences("whisper", Context.MODE_PRIVATE)

    private val turbo: String
        get() = WhisperOrtModelCatalog.MODEL

    /** SHA do ARQUIVO `probe.wav` (pino da ordem, o mesmo da R126). */
    private val shaProbeEsperado = "a2e9c1d11cff7e47bfbf75462f21ce23cb7663fcf19df1e9cf628334b3296540"

    /** SHA do PCM do mesmo clipe: é o que o terminal carrega como entrada. */
    private val shaPcmEsperado = "5c99c3ebc0de0b2561ff61e996f1051534f25fb8d337d6dc6f8d4d574d6d7b6f"

    private companion object {
        const val CELULA = "r133-turbo"
        const val FIXTURE = "probe.wav"

        /** Espera do terminal de UM job (a inferência é longa; o host mede). */
        const val ESPERA_JOB_MS = 1_200_000L

        /** Espera do diálogo de oferta aparecer na interface. */
        const val ESPERA_UI_MS = 20_000L

        /** Espera do job que a TELA redespacha depois do clique da oferta. */
        const val ESPERA_OFERTA_MS = 180_000L

        /**
         * Pedido SEM pacote ORT desta build.
         *
         * Os quatro rótulos oficiais da tela (`tiny`, `base`, `small`, `v3Turbo`)
         * resolvem para pacote ORT; a oferta `Usar turbo instalado` só existe no
         * ramo de pedido fora do catálogo ORT (`oferecerModeloNaoSuportadoOrt`).
         * `medium` é um modelo GGML que esta build não exporta: é o "outro
         * modelo" que produz a oferta do turbo na INTERFACE. O rótulo usado vai
         * declarado no recibo.
         */
        const val MODELO_SEM_PACOTE_ORT = "medium"

        const val ROTULO_CPU = "CPU"
        const val ROTULO_HIBRIDO = "NPU→CPU"
        const val ROTULO_NPU_W8A16 = "NPU W8A16"

        const val ROTA_CPU = "cpu"
        const val ROTA_HTP = "htp"
        const val ROTA_HIBRIDA = "htp-cpu"

        /** Prefixo curto do SHA do ZIP v2 (a identidade do pacote que abriu). */
        const val SHA_V2_CURTO = "ec25399a3c4e"

        /** Prefixo curto do SHA do ZIP v3 (a identidade do pacote que abriu). */
        const val SHA_V3_CURTO = "9a1b9e9712cc"
    }

    // ------------------------------------------------------------- laboratório

    /** `probe.wav` do APK de teste, conferido contra o pino da ordem. */
    private fun clipePinvado(c: CelulaR133): File {
        val destino = File(ctx.cacheDir, "r133-probe.wav")
        InstrumentationRegistry.getInstrumentation().context.assets.open(FIXTURE).use { fonte ->
            destino.outputStream().use { fonte.copyTo(it) }
        }
        assertEquals("SHA do probe.wav tem de ser o pinado", shaProbeEsperado, c.sha256(destino))
        return destino
    }

    /** Preferência sem valor gravado: é o "sem preferência" da matriz. */
    private fun semPreferencia() {
        prefs.edit().remove("ort_hardware").remove("whisper_threads").commit()
    }

    private fun preferencia(hardware: WhisperSelectors.Hardware, threads: Int = 4) {
        prefs.edit().putString("ort_hardware", hardware.name)
            .putInt("whisper_threads", threads).commit()
    }

    private fun estadoTurbo(): String =
        runCatching { WhisperOrtNpuPacote.estado(ctx).toString() }.getOrElse { "ERRO:${it.message}" }

    private fun conferenciaRapida(): String =
        runCatching { WhisperOrtNpuPacote.conferenciaRapida(ctx).toString() }
            .getOrElse { "ERRO:${it.message}" }

    private fun estadoPronto(): WhisperOrtNpuPacote.Estado.Pronto? =
        runCatching { WhisperOrtNpuPacote.estado(ctx) as? WhisperOrtNpuPacote.Estado.Pronto }.getOrNull()

    private fun versaoPacote(): String = estadoPronto()?.manifesto?.versao.orEmpty()

    private fun identidadeTurbo(): String =
        runCatching { WhisperOrtHtpRota.identidadeTurboCompleta() }.getOrDefault("")

    private fun v2Existe(): Boolean =
        File(WhisperOrtNpuPacote.raiz(ctx), WhisperOrtNpuPacote.VERSAO_ANTERIOR).isDirectory

    private fun v3Existe(): Boolean =
        File(WhisperOrtNpuPacote.raiz(ctx), WhisperOrtNpuPacote.VERSAO).isDirectory

    /** Estado do pacote ORT DO MODELO (o que a tela consulta antes de despachar). */
    private fun estadoOrt(): String =
        runCatching { WhisperOrtPackageFlow.estado(ctx, turbo).toString() }.getOrElse { "ERRO:${it.message}" }

    /**
     * Ativa o pacote ORT do turbo JÁ instalado (mesmo passo de quando o usuário
     * troca de modelo): sem ele a tela abre a oferta de download em vez de
     * transcrever. Devolve o resultado como texto para o recibo.
     */
    private fun ativarTurbo(): String = runCatching {
        WhisperOrtPackageInstaller.ativar(
            WhisperOrtPackageFlow.raiz(ctx),
            WhisperOrtModelCatalog.identity(turbo),
            WhisperOrtModelCatalog.conjuntoPara(turbo),
        ).toString()
    }.getOrElse { "ERRO: ${it.message}" }

    // ------------------------------------------------------------- despacho

    /**
     * Despacha pelo método da TELA e espera o terminal do MESMO job.
     *
     * A tela guarda o job aceito; a espera é pelo latch do resultado e, em
     * seguida, pelo terminal registrado na admissão — o mesmo caminho da R132.
     * Depois do terminal, espera a TELA liberar o job para o cenário seguinte.
     */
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

    /** A tela só aceita o próximo despacho depois de largar o job anterior. */
    private fun esperarTelaLivre(cenario: ActivityScenario<WhisperActivity>) {
        val limite = System.currentTimeMillis() + 120_000L
        while (System.currentTimeMillis() < limite) {
            var livre = false
            cenario.onActivity { activity -> livre = activity.jobOrtDaTelaParaTeste() == null }
            if (livre) return
            Thread.sleep(200L)
        }
    }

    // ------------------------------------------------------------- oferta

    private data class OfertaTurbo(
        val botaoClicado: String?,
        val jobId: String,
        val terminal: WhisperOrtAdmission.Terminal?,
    )

    private fun device(): UiDevice =
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    /**
     * Clica o botão positivo da oferta do turbo NA INTERFACE.
     *
     * O tema do app escreve o botão em CAIXA ALTA ("USAR TURBO INSTALADO");
     * procura-se pelo texto que contém "instalado" e começa com USAR/ATIVAR —
     * o botão neutro "USAR WHISPER.CPP" fica de fora. Devolve o texto clicado ou
     * `null` quando a oferta não está na tela.
     */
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

    /**
     * Cenário da oferta: pede um modelo SEM pacote ORT, a tela abre a oferta,
     * o botão do turbo é CLICADO e o job que a tela redespacha é esperado.
     *
     * Se a tela despachasse direto (sem oferecer), o clique não seria o caminho:
     * o recibo registra `botaoClicado = null` e a célula falha.
     */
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

    // ------------------------------------------------------------- asserções

    /** Terminal completo do job, com os dois pinos da ordem (arquivo e PCM). */
    private fun conferirTerminal(
        nome: String,
        terminal: WhisperOrtAdmission.Terminal?,
        rotulo: String,
    ) {
        assertNotNull("$nome: terminal completo", terminal)
        val t = terminal ?: return
        assertEquals("$nome: outcome", "SUCCESS", t.outcome)
        assertEquals("$nome: rotulo de hardware", rotulo, t.hardware)
        assertEquals("$nome: modelo efetivo", turbo, t.model)
        assertEquals("$nome: entrada e o PCM pinado", shaPcmEsperado, t.inputSha256)
        assertTrue("$nome: sem texto vazio", t.textBytes > 0)
        assertTrue("$nome: nao parcial", !t.partial)
    }

    /** Rotas pedida e efetiva do job, recortadas da janela do próprio job. */
    private fun conferirRota(nome: String, r: ResultadoJob, rota: String) {
        assertTrue("$nome: rota pedida ($rota) ausente: ${r.pedidas}", r.pedidas.contains(rota))
        assertTrue("$nome: rota efetiva ($rota) ausente: ${r.efetivas}", r.efetivas.contains(rota))
    }

    private fun rotuloDoTerminal(terminal: WhisperOrtAdmission.Terminal?): String =
        terminal?.hardware ?: "(sem terminal)"

    private fun mantemTelaAcesa(cenario: ActivityScenario<WhisperActivity>) {
        cenario.onActivity { activity ->
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---------------------------------------------------------------- método 1

    /**
     * T04.1 — laboratório SÓ com o v2, ORT do turbo ativo.
     *
     * Dois jobs separados no MESMO processo: `v2-sem-preferencia` (nenhuma
     * preferência gravada) e `v2-HYBRID`. O padrão do v2 é `NPU→CPU`; se o job
     * sem preferência entregar outro rótulo, a célula REGISTRA e FALHA com a
     * mensagem explícita — sem injetar preferência para mascarar.
     */
    @Test
    fun t04TurboV2SemPreferenciaEHybrid() {
        assertTrue("v2 tem de estar presente em ${WhisperOrtNpuPacote.raiz(ctx)}", v2Existe())
        assertTrue("esta sessao exige o v3 AUSENTE", !v3Existe())
        assertEquals(
            "versao do manifesto no laboratorio v2",
            WhisperOrtNpuPacote.VERSAO_ANTERIOR,
            versaoPacote(),
        )
        val c = CelulaR133(CELULA)
        val clipe = clipePinvado(c)
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            mantemTelaAcesa(cenario)
            c.anotar(
                "lab-v2",
                mapOf(
                    "versao" to versaoPacote(),
                    "identidade" to identidadeTurbo(),
                    "estado" to estadoTurbo(),
                    "conferencia_rapida" to conferenciaRapida(),
                    "ort_modelo_efetivo" to estadoOrt(),
                    "pref_inicial" to (prefs.getString("ort_hardware", null) ?: "(nenhuma)"),
                    "v2_existe" to v2Existe(),
                    "v3_existe" to v3Existe(),
                ),
            )

            // (1) NENHUMA preferência gravada.
            var terminalSemPref: WhisperOrtAdmission.Terminal? = null
            var jobSemPref = ""
            val rSemPref = c.job("v2-sem-preferencia") {
                semPreferencia()
                c.anotar(
                    "pre-v2-sem-preferencia",
                    mapOf(
                        "pref_hardware" to "(nenhuma)",
                        "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
                        "ativacao_ort" to ativarTurbo(),
                        "ort_modelo_efetivo" to estadoOrt(),
                        "identidade" to identidadeTurbo(),
                    ),
                )
                val (job, terminal) = despachar(cenario, clipe)
                jobSemPref = job
                terminalSemPref = terminal
            }
            val rotuloSemPref = rotuloDoTerminal(terminalSemPref)
            c.anotar(
                "rotulo-v2-sem-preferencia",
                mapOf(
                    "job" to jobSemPref,
                    "rotulo" to rotuloSemPref,
                    "rota_pedida" to rSemPref.pedidas.joinToString("|"),
                    "rota_efetiva" to rSemPref.efetivas.joinToString("|"),
                    "rota_abertura" to rSemPref.aberturas.joinToString(" | "),
                ),
            )
            // REGRESSÃO, não mascaramento: o padrão do v2 sem preferência é a
            // rota híbrida (encoder HTP + decoders CPU), rótulo NPU→CPU.
            assertEquals(
                "v2-sem-preferencia: REGRESSAO — o padrao do v2 sem preferencia e NPU→CPU; " +
                    "veio $rotuloSemPref (job=$jobSemPref efetivas=${rSemPref.efetivas})",
                ROTULO_HIBRIDO,
                terminalSemPref?.hardware,
            )
            conferirTerminal("v2-sem-preferencia", terminalSemPref, ROTULO_HIBRIDO)
            conferirRota("v2-sem-preferencia", rSemPref, ROTA_HIBRIDA)

            // (2) HYBRID explicitamente selecionado, 4 threads.
            var terminalHibrido: WhisperOrtAdmission.Terminal? = null
            var jobHibrido = ""
            val rHibrido = c.job("v2-HYBRID") {
                preferencia(WhisperSelectors.Hardware.HYBRID, 4)
                c.anotar(
                    "pre-v2-HYBRID",
                    mapOf(
                        "pref_hardware" to WhisperSelectors.Hardware.HYBRID.name,
                        "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
                        "ativacao_ort" to ativarTurbo(),
                        "ort_modelo_efetivo" to estadoOrt(),
                    ),
                )
                val (job, terminal) = despachar(cenario, clipe)
                jobHibrido = job
                terminalHibrido = terminal
            }
            c.anotar(
                "rotulo-v2-HYBRID",
                mapOf(
                    "job" to jobHibrido,
                    "rotulo" to rotuloDoTerminal(terminalHibrido),
                    "rota_pedida" to rHibrido.pedidas.joinToString("|"),
                    "rota_efetiva" to rHibrido.efetivas.joinToString("|"),
                    "rota_abertura" to rHibrido.aberturas.joinToString(" | "),
                ),
            )
            conferirTerminal("v2-HYBRID", terminalHibrido, ROTULO_HIBRIDO)
            conferirRota("v2-HYBRID", rHibrido, ROTA_HIBRIDA)
            assertEquals("threads efetivas no seletor", 4, WhisperOrtRoute.threadsEfetivos(ctx))
            assertTrue(
                "v2-HYBRID: a abertura tem de registrar decoders_cpu_threads=4: ${rHibrido.aberturas}",
                rHibrido.aberturas.any { it.contains("decoders_cpu_threads=4") },
            )

            // O laboratório não pode ter trocado de pacote no meio da sessão.
            val identidade = identidadeTurbo()
            c.anotar(
                "identidade-v2",
                mapOf("identidade" to identidade, "versao" to versaoPacote()),
            )
            assertTrue("identidade tem de nomear o v2: $identidade", identidade.contains(SHA_V2_CURTO))
            assertEquals(
                "versao v2 continua no manifesto",
                WhisperOrtNpuPacote.VERSAO_ANTERIOR,
                versaoPacote(),
            )
        }
    }

    // ---------------------------------------------------------------- método 2

    /**
     * T04.2 — preparo do v3 pela PORTA REAL do produto
     * (`WhisperOrtNpuPacote.instalar`): baixa o ZIP publicado, confere o SHA
     * pinado, extrai, verifica o manifesto arquivo a arquivo e grava o marcador.
     *
     * O recibo `v3-preparo` leva a versão, o SHA-256 do `manifest.json` EXTRAÍDO
     * e a identidade completa (que carrega o SHA do ZIP que abriu) — observados,
     * não presumidos.
     */
    @Test
    fun t04TurboV3PreparoPelaPortaReal() {
        val c = CelulaR133(CELULA)
        var resultado: Result<Unit>? = null
        var ms = 0L
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            mantemTelaAcesa(cenario)
            val r = c.job("v3-preparo") {
                val t0 = System.nanoTime()
                resultado = WhisperOrtNpuPacote.instalar(ctx)
                ms = (System.nanoTime() - t0) / 1_000_000L
                c.anotar(
                    "pre-v3-preparo",
                    mapOf(
                        "fonte" to WhisperOrtNpuPacote.URL_PACOTE,
                        "sha_zip_pinado_v3" to WhisperOrtNpuPacote.SHA256_ZIP,
                        "v2_existe_antes" to v2Existe(),
                    ),
                )
            }
            val pronto = estadoPronto()
            val versao = pronto?.manifesto?.versao.orEmpty()
            val manifesto = pronto?.manifesto
            val shaManifesto = runCatching {
                val arquivo = File(requireNotNull(pronto).dir, WhisperOrtNpuPacote.NOME_MANIFESTO)
                c.sha256(arquivo)
            }.getOrElse { "ERRO:${it.message}" }
            val textoResultado = resultado
                ?.fold({ "OK" }, { "ERRO: ${it.message}" })
                ?: "(corpo nao executou)"
            c.anotar(
                "v3-preparo",
                mapOf(
                    "resultado" to textoResultado,
                    "ms" to ms,
                    "versao" to versao,
                    "sha_manifesto_observado" to shaManifesto,
                    "sha_zip_pinado_v3" to WhisperOrtNpuPacote.sha256DoPacote(versao),
                    "identidade" to identidadeTurbo(),
                    "ponta_a_ponta" to (manifesto?.pontaAPonta ?: false),
                    "arquivos_no_manifesto" to (manifesto?.itens?.size ?: 0),
                    "conferencia_rapida" to conferenciaRapida(),
                    "estado" to estadoTurbo(),
                    "v2_existe" to v2Existe(),
                    "v3_existe" to v3Existe(),
                    "logcat_linhas" to r.linhasLogcat,
                ),
            )
            assertTrue("instalacao v3 falhou: ${resultado?.exceptionOrNull()?.message}", resultado?.isSuccess == true)
            assertEquals("versao instalada", WhisperOrtNpuPacote.VERSAO, versao)
            assertTrue("v3 de ponta a ponta", manifesto?.pontaAPonta == true)
            assertTrue(
                "manifesto extraido tem de ter SHA-256 de 64 digitos: $shaManifesto",
                shaManifesto.length == 64,
            )
            assertTrue(
                "conferencia rapida do v3 tem de ser Ok: ${conferenciaRapida()}",
                conferenciaRapida().startsWith("Ok"),
            )
            assertTrue("v3 existe em disco", v3Existe())
            assertTrue(
                "preparo nao despacha job: pedidas=${r.pedidas} efetivas=${r.efetivas}",
                r.pedidas.isEmpty() && r.efetivas.isEmpty(),
            )
            val identidade = identidadeTurbo()
            assertTrue("identidade tem de nomear o v3: $identidade", identidade.contains(SHA_V3_CURTO))
        }
    }

    // ---------------------------------------------------------------- método 3

    /**
     * T04.3 — v3 instalado, quatro jobs separados no MESMO processo:
     * (1) sem preferência, `NPU W8A16` de ponta a ponta;
     * (2) `HYBRID`, `NPU→CPU` com `decoders_cpu_threads=4` na abertura;
     * (3) CPU explícita, sem abrir HTP;
     * (4) a oferta `USAR TURBO INSTALADO` CLICADA NA INTERFACE a partir de um
     * modelo sem pacote ORT, com o turbo entrando como modelo efetivo
     * consentido (adaptação declarada no recibo).
     */
    @Test
    fun t04TurboV3SemPreferenciaHybridCpuEOferta() {
        assertEquals("esta sessao exige o v3 instalado", WhisperOrtNpuPacote.VERSAO, versaoPacote())
        assertTrue("v3 tem de estar em disco", v3Existe())
        val c = CelulaR133(CELULA)
        val clipe = clipePinvado(c)
        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            mantemTelaAcesa(cenario)
            c.anotar(
                "lab-v3",
                mapOf(
                    "versao" to versaoPacote(),
                    "identidade" to identidadeTurbo(),
                    "estado" to estadoTurbo(),
                    "conferencia_rapida" to conferenciaRapida(),
                    "ort_modelo_efetivo" to estadoOrt(),
                ),
            )

            // (1) SEM preferência: a rota padrão é a HTP de ponta a ponta.
            var terminalNpu: WhisperOrtAdmission.Terminal? = null
            val rNpu = c.job("v3-sem-preferencia") {
                semPreferencia()
                c.anotar(
                    "pre-v3-sem-preferencia",
                    mapOf(
                        "pref_hardware" to "(nenhuma)",
                        "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
                        "ativacao_ort" to ativarTurbo(),
                        "ort_modelo_efetivo" to estadoOrt(),
                        "identidade" to identidadeTurbo(),
                    ),
                )
                terminalNpu = despachar(cenario, clipe).second
            }
            c.anotar(
                "rotulo-v3-sem-preferencia",
                mapOf(
                    "rotulo" to rotuloDoTerminal(terminalNpu),
                    "rota_pedida" to rNpu.pedidas.joinToString("|"),
                    "rota_efetiva" to rNpu.efetivas.joinToString("|"),
                    "rota_abertura" to rNpu.aberturas.joinToString(" | "),
                ),
            )
            conferirTerminal("v3-sem-preferencia", terminalNpu, ROTULO_NPU_W8A16)
            conferirRota("v3-sem-preferencia", rNpu, ROTA_HTP)
            assertTrue(
                "v3 sem preferencia tem de abrir a HTP de ponta a ponta: ${rNpu.aberturas}",
                rNpu.aberturas.any { it.startsWith("rota=htp-ponta-a-ponta") },
            )

            // (2) HYBRID: encoder na NPU e decoders na CPU, com 4 threads.
            var terminalHibrido: WhisperOrtAdmission.Terminal? = null
            val rHibrido = c.job("v3-HYBRID") {
                preferencia(WhisperSelectors.Hardware.HYBRID, 4)
                c.anotar(
                    "pre-v3-HYBRID",
                    mapOf(
                        "pref_hardware" to WhisperSelectors.Hardware.HYBRID.name,
                        "threads_pref" to WhisperOrtRoute.threadsEfetivos(ctx),
                        "ativacao_ort" to ativarTurbo(),
                        "ort_modelo_efetivo" to estadoOrt(),
                    ),
                )
                terminalHibrido = despachar(cenario, clipe).second
            }
            c.anotar(
                "rotulo-v3-HYBRID",
                mapOf(
                    "rotulo" to rotuloDoTerminal(terminalHibrido),
                    "rota_pedida" to rHibrido.pedidas.joinToString("|"),
                    "rota_efetiva" to rHibrido.efetivas.joinToString("|"),
                    "rota_abertura" to rHibrido.aberturas.joinToString(" | "),
                ),
            )
            conferirTerminal("v3-HYBRID", terminalHibrido, ROTULO_HIBRIDO)
            conferirRota("v3-HYBRID", rHibrido, ROTA_HIBRIDA)
            assertEquals("threads efetivas no seletor", 4, WhisperOrtRoute.threadsEfetivos(ctx))
            assertTrue(
                "HYBRID: a abertura tem de registrar decoders_cpu_threads=4: ${rHibrido.aberturas}",
                rHibrido.aberturas.any { it.contains("decoders_cpu_threads=4") },
            )

            // (3) CPU explícita: rota CPU, nada de HTP aberto, nada baixado.
            var terminalCpu: WhisperOrtAdmission.Terminal? = null
            val rCpu = c.job("cpu-explicita") {
                preferencia(WhisperSelectors.Hardware.CPU, 4)
                c.anotar(
                    "pre-cpu-explicita",
                    mapOf(
                        "pref_hardware" to WhisperSelectors.Hardware.CPU.name,
                        "ativacao_ort" to ativarTurbo(),
                        "ort_modelo_efetivo" to estadoOrt(),
                    ),
                )
                terminalCpu = despachar(cenario, clipe).second
            }
            c.anotar(
                "rotulo-cpu-explicita",
                mapOf(
                    "rotulo" to rotuloDoTerminal(terminalCpu),
                    "rota_pedida" to rCpu.pedidas.joinToString("|"),
                    "rota_efetiva" to rCpu.efetivas.joinToString("|"),
                    "rota_abertura" to rCpu.aberturas.joinToString(" | "),
                ),
            )
            conferirTerminal("cpu-explicita", terminalCpu, ROTULO_CPU)
            conferirRota("cpu-explicita", rCpu, ROTA_CPU)
            assertTrue("CPU explicita nao abre HTP: ${rCpu.aberturas}", rCpu.aberturas.isEmpty())

            // (4) A OFERTA DO TURBO, CLICADA NA INTERFACE a partir de outro modelo.
            var oferta: OfertaTurbo? = null
            val rOferta = c.job("turbo-pela-oferta") {
                preferencia(WhisperSelectors.Hardware.NPU, 4)
                c.anotar(
                    "pre-turbo-oferta",
                    mapOf(
                        "modelo_da_tela" to MODELO_SEM_PACOTE_ORT,
                        "modelo_consentido" to turbo,
                        "ativacao_ort" to ativarTurbo(),
                        "ort_modelo_efetivo" to estadoOrt(),
                    ),
                )
                oferta = usoTurboPelaOferta(cenario, clipe, MODELO_SEM_PACOTE_ORT)
            }
            val aceite = oferta ?: OfertaTurbo(null, "", null)
            c.anotar(
                "oferta-turbo",
                mapOf(
                    "botao_clicado" to (aceite.botaoClicado ?: "(nenhuma oferta na tela)"),
                    "job" to aceite.jobId,
                    "modelo_da_tela" to MODELO_SEM_PACOTE_ORT,
                    "modelo_consentido" to turbo,
                    "adaptacao" to "clique pela INTERFACE (UiDevice, padrao C4A/R124) e espera do job " +
                        "redespachado por jobOrtDaTelaParaTeste(); nada de reflexao nova",
                    "rota_pedida" to rOferta.pedidas.joinToString("|"),
                    "rota_efetiva" to rOferta.efetivas.joinToString("|"),
                    "rota_abertura" to rOferta.aberturas.joinToString(" | "),
                ),
            )
            assertNotNull(
                "a oferta 'USAR TURBO INSTALADO' tem de aparecer na interface e ser clicada",
                aceite.botaoClicado,
            )
            assertTrue(
                "a tela tem de despachar o turbo depois do clique da oferta (job='${aceite.jobId}')",
                aceite.jobId.isNotBlank(),
            )
            conferirTerminal("turbo-pela-oferta", aceite.terminal, ROTULO_NPU_W8A16)
            conferirRota("turbo-pela-oferta", rOferta, ROTA_HTP)
        }
    }
}
