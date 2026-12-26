package br.gov.sp.pcsp.launcher

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R134/T04 — CAPACIDADE com replay real + CANCELAMENTO no PJA110.
 *
 * Fecha as duas pendências da R133:
 * - capacidade: a R133 terminou o job NPU com `replay_na_cpu=false` (o clipe
 *   de 20,94 s não atinge 199 sozinho) e fez o "replay" como um 2º job CPU
 *   separado. Aqui o limite é exercido de verdade em dois níveis: (1)
 *   posições 198/199/200 no backend REAL do small (198 válido, 199 lança
 *   `CapacidadeExcedida` com `limite:199`, 200 controle em janela nova);
 *   (2) despacho real com o gatilho de teste (`limiteHtpParaTeste`, R115,
 *   estendido ao small na R134) disparando o replay AUTOMÁTICO na CPU do
 *   MESMO pedido (`replay_na_cpu=true`, motivo no recibo e no logcat, texto
 *   igual à referência CPU). `falhas:<identidade>` NÃO incrementa (decisão
 *   R134: replay por capacidade não é defeito do pacote).
 * - cancelamento: em voo e antes de qualquer replay → `CANCELLED`, sem
 *   `SUCCESS` tardio e sem mexer no contador de falhas (a R133 não executou).
 */
class WhisperNpuR134T04CapacidadeTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private val modeloSmall = WhisperOrtModelCatalog.MODEL_SMALL

    /** Clipe longo pinado da R131 (20,94 s, cabe na janela de 30 s). */
    private val nomeClipe = "ptbr-test_1782"
    private val bytesClipe = 670_124L
    private val shaClipe = "dbebd378e4e17c333ae5e2faa2f92f47f8f985a73488a4e107e79e45586bce6e"

    /** Gatilho de teste do replay: força o limite bem antes do 199 real. */
    private val limiteGatilho = 12

    // ------------------------------------------------------------ capacidade

    @Test
    fun t04CapacidadeReplayRealNoProdutor() {
        val celula = CelulaR134("capacidade-replay-real")
        WhisperOrtHtpRota.iniciar(ctx)
        WhisperOrtHtpRota.limiteHtpParaTeste = null
        try {
            val clipe = clipePinado(celula)
            val leitura = WhisperOrtWav.ler(clipe.readBytes())
            val pcm = leitura as? WhisperOrtWav.Leitura.Pcm
                ?: throw AssertionError("BLOQUEADO: o clipe pinado não é PCM 16 kHz mono: $leitura")
            val identidade = identidadeSmallOuFalhar()
            val chaveModelo = chaveDeFalhas(identidade)
            val falhasAntes = contador(chaveModelo)
            val runtimeAntes = contador(WhisperNpuFalha.CHAVE_RUNTIME)
            val quant = pacoteSmallOuFalhar().quantizado
            cAnotarPre(celula, clipe, pcm, identidade, chaveModelo, falhasAntes, runtimeAntes, quant)

            // Guarda de rota ANTES do stepping: admite HTP e captura o snapshot
            // do modelo (o abrirSmall da R134 recusa sem snapshot).
            celula.anotar("pacote-ort-small", mapOf("estado" to garantirOrt(modeloSmall)))
            val rotaSmall = WhisperOrtHtpRota.rotaDoPedido(modeloSmall)
            if (rotaSmall != WhisperOrtHtpAdmissao.ROTA_HTP) {
                throw AssertionError(
                    "BLOQUEADO: a rota do small não é HTP ($rotaSmall) motivo=${WhisperOrtHtpRota.motivoRota()}",
                )
            }

            ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
                cenario.onActivity {
                    it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }

                // ---------- parte 1: 198/199/200 no backend REAL do small ----------
                // Exceção tipada (sem volta silenciosa): o small não oferece
                // NPU→CPU, então o limite vira CapacidadeExcedida e o produtor
                // refaz o pedido na CPU (parte 3, com o gatilho).
                val pequeno = abrirBackendSmall()
                try {
                    // Janela de 30 s (80 bins × 3000 quadros) com áudio sintético.
                    val mel = FloatArray(quant.melBins * 3000) { i ->
                        (-0.6f + 0.4f * kotlin.math.sin(i / 97.0).toFloat())
                    }
                    val prompt = intArrayOf(50257, 50258, 50265)
                    val abertura = pequeno.start(pequeno.encode(mel), prompt)
                    assertEquals("logits da abertura do small", quant.vocab, abertura.size)

                    var ultimo = abertura
                    var passos = 0
                    val janela198 = celula.job("posicao-198-valida") {
                        while (consumidos(pequeno) <= WhisperNpuModelos.ULTIMA_POSICAO_VALIDA) {
                            ultimo = pequeno.step(escolher(ultimo, passos))
                            passos += 1
                        }
                    }
                    assertEquals("196 passos gerados na janela (posições 3..198)", 196, passos)
                    assertEquals(
                        "posição 198 consumida: 199 posições no cache",
                        WhisperNpuModelos.POSICOES_PASSADO,
                        consumidos(pequeno),
                    )
                    assertNull("nenhuma interrupção por capacidade até a posição 198", pequeno.motivoCapacidade)
                    assertTrue("janela do logcat existe", janela198.linhasLogcat > 0)

                    var falha199: Throwable? = null
                    val janela199 = celula.job("posicao-199-limite") {
                        falha199 = runCatching { pequeno.step(escolher(ultimo, passos)) }.exceptionOrNull()
                    }
                    val capacidade = falha199 as? WhisperOrtCapacidadeExcedida
                        ?: throw AssertionError(
                            "posição 199 tem de lançar CapacidadeExcedida, achado=$falha199",
                        )
                    assertTrue(
                        "motivo do limite é limite:199 (${capacidade.message})",
                        (capacidade.message ?: "").contains("limite:199"),
                    )
                    assertEquals("motivo registrado é limite:199", "limite:199", pequeno.motivoCapacidade)
                    assertTrue("janela do logcat do limite", janela199.linhasLogcat > 0)

                    val janela200 = celula.job("posicao-200-controle") {
                        pequeno.start(pequeno.encode(mel), prompt)
                        ultimo = pequeno.step(escolher(abertura, 0))
                    }
                    assertTrue("janela nova aceita passo (controle 200)", janela200.linhasLogcat > 0)
                    celula.anotar("posicoes-198-199-200", mapOf(
                        "passos_ate_198" to passos,
                        "motivo_limite_199" to (capacidade.message ?: "-"),
                        "posicao_200_ok" to true,
                    ))
                } finally {
                    runCatching { pequeno.close() }
                }

                // Capacidade NÃO é falha: nenhum contador pode ter mudado.
                assertEquals("limite de cache não conta falha da identidade", falhasAntes, contador(chaveModelo))
                assertEquals("limite de cache não conta falha de runtime", runtimeAntes, contador(WhisperNpuFalha.CHAVE_RUNTIME))

                // ---------- parte 2: referência CPU do MESMO clipe (small) ----------
                aguardarTelaLivre(cenario)
                var primeiro: Desfecho? = null
                celula.job("referencia-cpu") {
                    armar(WhisperSelectors.Hardware.CPU)
                    primeiro = despachar(cenario, clipe, modeloSmall)
                }
                val terminalPrimeiro = primeiro?.terminal
                    ?: throw AssertionError("a referência CPU não publicou terminal: ${primeiro?.resultado}")
                assertEquals("a referência CPU precisa SUCCESS", "SUCCESS", terminalPrimeiro.outcome)
                assertEquals("rótulo honesto da referência", "CPU", terminalPrimeiro.hardware)
                val palavrasPrimeiro = palavras(terminalPrimeiro.text)
                assertTrue("a referência CPU precisa produzir texto", palavrasPrimeiro > 0)

                // ---------- parte 3: NPU com gatilho → replay AUTOMÁTICO ----------
                // O gatilho (R115, estendido ao small na R134) baixa o teto da
                // janela para K passos: o backend lança CapacidadeExcedida e o
                // produtor refaz o MESMO pedido na CPU, sem contar falha.
                aguardarTelaLivre(cenario)
                var npu: Desfecho? = null
                val janelaNpu = celula.job("pedido-npu-com-gatilho") {
                    armar(WhisperSelectors.Hardware.NPU)
                    WhisperOrtHtpRota.limiteHtpParaTeste = limiteGatilho
                    try {
                        npu = despachar(cenario, clipe, modeloSmall)
                    } finally {
                        WhisperOrtHtpRota.limiteHtpParaTeste = null
                    }
                }
                val terminalNpu = npu?.terminal
                    ?: throw AssertionError("o pedido NPU não publicou terminal: ${npu?.resultado}")
                assertEquals("o pedido com gatilho precisa SUCCESS", "SUCCESS", terminalNpu.outcome)
                val motivoReplay = Regex("replay=([^\\s]+)").find(recorte(celula, "pedido-npu-com-gatilho"))
                    ?.groupValues?.get(1) ?: "-"
                val rodouNaCpu = terminalNpu.hardware == "CPU"
                val replayNaCpu = rodouNaCpu && motivoReplay.startsWith("limite:")
                celula.anotar("desfecho-npu-gatilho", mapOf(
                    "hardware" to terminalNpu.hardware,
                    "rota_pedida_log" to janelaNpu.pedidas.joinToString("|"),
                    "rota_efetiva_log" to janelaNpu.efetivas.joinToString("|"),
                    "replay" to motivoReplay,
                    "replay_na_cpu" to replayNaCpu,
                    "palavras" to palavras(terminalNpu.text),
                    "palavras_referencia" to palavrasPrimeiro,
                    "texto_sha" to terminalNpu.textSha256,
                    "texto_sha_referencia" to terminalPrimeiro.textSha256,
                ))
                assertTrue(
                    "o gatilho tem de disparar o replay automático na CPU do MESMO pedido " +
                        "(hardware=${terminalNpu.hardware} replay=$motivoReplay)",
                    replayNaCpu,
                )
                assertEquals("texto do replay igual à referência (palavras)", palavrasPrimeiro, palavras(terminalNpu.text))
                assertEquals("texto do replay igual à referência (bytes)", terminalPrimeiro.textBytes, terminalNpu.textBytes)
                assertEquals("texto do replay igual à referência (sha)", terminalPrimeiro.textSha256, terminalNpu.textSha256)
                assertEquals("o replay não contou falha da identidade", falhasAntes, contador(chaveModelo))
                assertEquals("o replay não contou falha de runtime", runtimeAntes, contador(WhisperNpuFalha.CHAVE_RUNTIME))
                assertNull("gatilho sempre restaurado", WhisperOrtHtpRota.limiteHtpParaTeste)
            }
        } finally {
            WhisperOrtHtpRota.limiteHtpParaTeste = null
        }
    }

    // ---------------------------------------------------------- cancelamento

    @Test
    fun t04CancelamentoEmVooEAntesDoReplay() {
        val celula = CelulaR134("cancelamento-em-voo-antes-do-replay")
        WhisperOrtHtpRota.iniciar(ctx)
        val clipe = clipePinado(celula)
        val identidade = identidadeSmallOuFalhar()
        val chaveModelo = chaveDeFalhas(identidade)
        val falhasAntes = contador(chaveModelo)
        val runtimeAntes = contador(WhisperNpuFalha.CHAVE_RUNTIME)
        val rotaSmall = WhisperOrtHtpRota.rotaDoPedido(modeloSmall)
        if (rotaSmall != WhisperOrtHtpAdmissao.ROTA_HTP) {
            throw AssertionError(
                "BLOQUEADO: a rota do small não é HTP ($rotaSmall) motivo=${WhisperOrtHtpRota.motivoRota()}",
            )
        }
        celula.anotar("pre-registro", mapOf(
            "clipe" to clipe.name,
            "clipe_bytes" to clipe.length(),
            "clipe_sha256" to shaClipe,
            "modelo" to modeloSmall,
            "identidade_npu" to identidade,
            "chave_falhas_modelo" to chaveModelo,
            "chave_falhas_runtime" to WhisperNpuFalha.CHAVE_RUNTIME,
            "falhas_modelo_antes" to falhasAntes,
            "falhas_runtime_antes" to runtimeAntes,
            "rota_small" to rotaSmall,
            "cancelamentos" to "1) em voo, logo após a admissão; 2) em voo, antes de qualquer replay",
        ))

        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            cenario.onActivity {
                it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            celula.anotar("pacote-ort-small", mapOf("estado" to garantirOrt(modeloSmall)))

            aguardarTelaLivre(cenario)
            var referencia: Desfecho? = null
            celula.job("referencia-cpu") {
                armar(WhisperSelectors.Hardware.CPU)
                referencia = despachar(cenario, clipe, modeloSmall)
            }
            val terminalRef = referencia?.terminal
                ?: throw AssertionError("a referência CPU não publicou terminal: ${referencia?.resultado}")
            assertEquals("a referência precisa SUCCESS", "SUCCESS", terminalRef.outcome)
            val palavrasRef = palavras(terminalRef.text)
            assertTrue("a referência precisa produzir texto", palavrasRef > 0)

            aguardarTelaLivre(cenario)
            var aceitoEmVoo = false
            var terminalEmVoo: WhisperOrtAdmission.Terminal? = null
            var donoEmVoo: WhisperOrtAdmission.Job? = null
            celula.job("cancelamento-em-voo") {
                armar(WhisperSelectors.Hardware.NPU)
                val voo = iniciarDespacho(cenario, clipe, modeloSmall)
                donoEmVoo = voo.job
                aceitoEmVoo = WhisperOrtRoute.cancelar(voo.job)
                terminalEmVoo = voo.aguardarTerminal()
            }
            val jobEmVoo = donoEmVoo ?: throw AssertionError("sem job no cancelamento em voo")
            assertTrue("a porta do produto aceitou o cancelamento em voo", aceitoEmVoo)
            val t1 = terminalEmVoo ?: throw AssertionError("job cancelado em voo ficou sem terminal")
            assertEquals("cancelamento em voo termina CANCELLED", "CANCELLED", t1.outcome)
            assertTrue("cancelado é parcial por definição", t1.partial)
            Thread.sleep(5_000L)
            val depoisDeVoo = WhisperOrtRoute.terminalDe(jobEmVoo)
            assertEquals("terminal único: nada tardio sobrescreve", t1, depoisDeVoo)
            assertEquals("nenhum SUCCESS tardio", "CANCELLED", depoisDeVoo?.outcome)
            val janelaVoo = recorte(celula, "cancelamento-em-voo")
            assertFalse("cancelar não desliga a rota", janelaVoo.contains("rota=htp DESLIGADA"))
            assertFalse("job cancelado não publica desfecho de rota", janelaVoo.contains("ort-rota efetiva="))

            aguardarTelaLivre(cenario)
            var aceitoAntes = false
            var atrasadoRecusado = true
            var terminalAntes: WhisperOrtAdmission.Terminal? = null
            celula.job("cancelamento-antes-do-replay") {
                armar(WhisperSelectors.Hardware.NPU)
                val voo = iniciarDespacho(cenario, clipe, modeloSmall)
                aceitoAntes = WhisperOrtRoute.cancelar(voo.job)
                terminalAntes = voo.aguardarTerminal()
                atrasadoRecusado = !WhisperOrtRoute.cancelar(voo.job)
            }
            assertTrue("a porta do produto aceitou o cancelamento", aceitoAntes)
            val t2 = terminalAntes ?: throw AssertionError("job cancelado ficou sem terminal")
            assertEquals("cancelamento termina CANCELLED", "CANCELLED", t2.outcome)
            assertTrue("cancelado é parcial por definição", t2.partial)
            assertTrue("pedido atrasado de cancelamento é recusado", atrasadoRecusado)
            val janelaAntes = recorte(celula, "cancelamento-antes-do-replay")
            assertFalse("nenhum replay foi iniciado depois do cancelamento", janelaAntes.contains("ort-rota efetiva="))
            assertFalse("cancelamento não chamou registrarFalha", janelaAntes.contains("rota=htp DESLIGADA"))

            aguardarTelaLivre(cenario)
            var replay: Desfecho? = null
            celula.job("replay-do-mesmo-pedido-depois-do-cancelamento") {
                armar(WhisperSelectors.Hardware.CPU)
                replay = despachar(cenario, clipe, modeloSmall)
            }
            val terminalReplay = replay?.terminal
                ?: throw AssertionError("o replay depois do cancelamento ficou sem terminal")
            assertEquals("o replay depois do cancelamento precisa SUCCESS", "SUCCESS", terminalReplay.outcome)
            assertEquals("rótulo do replay", "CPU", terminalReplay.hardware)
            assertEquals("mesma contagem de palavras", palavrasRef, palavras(terminalReplay.text))
            assertEquals("mesmos bytes", terminalRef.textBytes, terminalReplay.textBytes)

            celula.anotar("cancelamento", mapOf(
                "job_em_voo" to jobEmVoo.jobId,
                "outcome_em_voo" to t1.outcome,
                "parcial_em_voo" to t1.partial,
                "outcome_antes_replay" to t2.outcome,
                "parcial_antes_replay" to t2.partial,
                "cancelamento_atrasado_recusado" to atrasadoRecusado,
                "palavras_replay" to palavras(terminalReplay.text),
                "palavras_primeiro" to palavrasRef,
                "texto_sha_replay" to terminalReplay.textSha256,
                "texto_sha_primeiro" to terminalRef.textSha256,
                "falhas_modelo_antes" to falhasAntes,
                "falhas_modelo_depois" to contador(chaveModelo),
                "falhas_runtime_antes" to runtimeAntes,
                "falhas_runtime_depois" to contador(WhisperNpuFalha.CHAVE_RUNTIME),
            ))
            assertEquals("cancelamento não mexeu no contador da identidade", falhasAntes, contador(chaveModelo))
            assertEquals("cancelamento não mexeu no contador de runtime", runtimeAntes, contador(WhisperNpuFalha.CHAVE_RUNTIME))
        }
    }

    // ------------------------------------------------------------- infraestrutura

    private fun cAnotarPre(
        celula: CelulaR134,
        clipe: File,
        pcm: WhisperOrtWav.Leitura.Pcm,
        identidade: String,
        chaveModelo: String,
        falhasAntes: Int,
        runtimeAntes: Int,
        quant: PacoteQuant,
    ) {
        celula.anotar("pre-registro", mapOf(
            "clipe" to clipe.name,
            "clipe_bytes" to clipe.length(),
            "clipe_sha256" to shaClipe,
            "clipe_amostras" to pcm.amostras.size,
            "clipe_duracao_s" to WhisperOrtPcm.durationSeconds(pcm.amostras.size),
            "clipe_rms" to WhisperOrtPcm.rms(pcm.amostras),
            "clipe_pico" to WhisperOrtPcm.peak(pcm.amostras),
            "clipe_silencio_digital" to WhisperOrtPcm.isDigitalSilence(pcm.amostras),
            "vad" to LocalVad.Selection().label,
            "vad_aplicado" to false,
            "referencia_cpu_palavras" to referenciaPalavras(clipe),
            "modelo" to modeloSmall,
            "identidade_npu" to identidade,
            "posicoes_cache" to quant.cachePosicoes,
            "posicoes_passado" to quant.cacheSelfPassado,
            "contrato_cache_self" to WhisperOrtHtpContrato.POSICOES_CACHE_SELF,
            "ultima_posicao_valida" to WhisperNpuModelos.ULTIMA_POSICAO_VALIDA,
            "gatilho_teste_posicoes" to limiteGatilho,
            "posicao_198" to WhisperNpuModelos.posicaoCache(198).name,
            "posicao_199" to WhisperNpuModelos.posicaoCache(199).name,
            "posicao_200" to WhisperNpuModelos.posicaoCache(200).name,
            "chave_falhas_modelo" to chaveModelo,
            "chave_falhas_runtime" to WhisperNpuFalha.CHAVE_RUNTIME,
            "falhas_modelo_antes" to falhasAntes,
            "falhas_runtime_antes" to runtimeAntes,
            "threads" to WhisperOrtRoute.threadsEfetivos(ctx),
        ))
        assertEquals(
            "o manifesto do small publica as 199 posições de passado do contrato",
            WhisperNpuModelos.POSICOES_PASSADO,
            quant.cacheSelfPassado,
        )
        assertEquals("198 é VALIDA", WhisperNpuModelos.Posicao.VALIDA, WhisperNpuModelos.posicaoCache(198))
        assertEquals("199 é LIMITE", WhisperNpuModelos.Posicao.LIMITE, WhisperNpuModelos.posicaoCache(199))
        assertEquals("200 é FORA_DO_CACHE", WhisperNpuModelos.Posicao.FORA_DO_CACHE, WhisperNpuModelos.posicaoCache(200))
    }

    private fun clipePinado(celula: CelulaR134): File {
        val pastas = listOf("r131-fixtures", "r130-fixtures")
            .map { File(ctx.getExternalFilesDir(null), it) }
        val arquivo = pastas.map { File(it, "$nomeClipe.wav") }.firstOrNull { it.isFile }
            ?: throw AssertionError("BLOQUEADO: $nomeClipe.wav ausente em " + pastas.joinToString("; ") { it.path })
        assertEquals("bytes do clipe pinado ($nomeClipe)", bytesClipe, arquivo.length())
        assertEquals("SHA-256 do clipe pinado ($nomeClipe)", shaClipe, celula.sha256(arquivo))
        return arquivo
    }

    private fun pacoteSmallOuFalhar(): WhisperNpuFloatPacotes.Estado.Pronto {
        val estado = runCatching { WhisperNpuFloatPacotes.estado(ctx, modeloSmall) }
            .getOrElse { WhisperNpuFloatPacotes.Estado.Invalido("estado:${it.message}") }
        return estado as? WhisperNpuFloatPacotes.Estado.Pronto
            ?: throw AssertionError("BLOQUEADO: pacote NPU do small não está Pronto — $estado")
    }

    private fun identidadeSmallOuFalhar(): String {
        val pronto = pacoteSmallOuFalhar()
        return WhisperOrtHtpRota.identidadeNpu(modeloSmall)
            ?: throw AssertionError("BLOQUEADO: identidade NPU do small ausente para ${pronto.dir}")
    }

    /** Backend W8A16 do MESMO modelo, pela fábrica do produto. */
    private fun abrirBackendSmall(): WhisperOrtHtpSmallBackend {
        val backend = runCatching {
            WhisperOrtHtpRota.abrirSmall(modeloSmall, WhisperOrtSession.DEFAULT_THREADS)
        }.getOrElse {
            throw AssertionError(
                "BLOQUEADO: a fábrica do produto não abriu o backend do small: " +
                    "${it.javaClass.simpleName}: ${it.message}",
                it,
            )
        }
        return backend as? WhisperOrtHtpSmallBackend
            ?: throw AssertionError("BLOQUEADO: o backend do small não é o W8A16 (${backend.javaClass.simpleName})")
    }

    /** Posições já consumidas na janela atual: prompt + passos gerados. */
    private fun consumidos(backend: WhisperOrtHtpSmallBackend): Int =
        backend.tokensPrompt + backend.passosHtp

    /** Token determinístico do passo: argmax deslocado pelo índice (nunca EOS fixo). */
    private fun escolher(logits: FloatArray, passo: Int): Int {
        var melhor = 0
        var valor = if (logits.isEmpty()) 0f else logits[0]
        for (i in logits.indices) {
            if (logits[i] > valor) {
                valor = logits[i]
                melhor = i
            }
        }
        return (melhor + passo).coerceIn(0, if (logits.isEmpty()) 0 else logits.size - 1)
    }

    private fun garantirOrt(modelo: String): String {
        val ativacao = runCatching {
            WhisperOrtPackageInstaller.ativar(
                WhisperOrtPackageFlow.raiz(ctx),
                WhisperOrtModelCatalog.identity(modelo),
                WhisperOrtModelCatalog.conjuntoPara(modelo),
            )
        }.getOrElse { "ERRO:${it.javaClass.simpleName}:${it.message}" }
        val estado = runCatching { WhisperOrtPackageFlow.estado(ctx, modelo) }
            .getOrElse { WhisperOrtPackageFlow.Estado.Invalido("estado:${it.message}") }
        if (estado !is WhisperOrtPackageFlow.Estado.Pronto) {
            throw AssertionError("BLOQUEADO: pacote ORT de $modelo não está pronto ($estado); ativação=$ativacao")
        }
        return "${estado.versionKey} ativacao=$ativacao"
    }

    private fun armar(hardware: WhisperSelectors.Hardware) {
        ctx.getSharedPreferences("whisper", Context.MODE_PRIVATE)
            .edit().putString("ort_hardware", hardware.name).commit()
    }

    private class EmVoo {
        @Volatile var job: WhisperOrtAdmission.Job? = null
        @Volatile var resultado: WhisperOrtRoute.Result? = null
        val pronto = CountDownLatch(1)

        fun aguardarTerminal(limiteMs: Long = 1_200_000L): WhisperOrtAdmission.Terminal? {
            val dono = job ?: return null
            pronto.await(limiteMs, TimeUnit.MILLISECONDS)
            val limite = System.currentTimeMillis() + limiteMs
            while (System.currentTimeMillis() < limite) {
                WhisperOrtRoute.terminalDe(dono)?.let { return it }
                Thread.sleep(200L)
            }
            return WhisperOrtRoute.terminalDe(dono)
        }
    }

    private class Desfecho(
        val job: WhisperOrtAdmission.Job,
        val terminal: WhisperOrtAdmission.Terminal?,
        val resultado: WhisperOrtRoute.Result?,
    )

    private fun iniciarDespacho(
        cenario: ActivityScenario<WhisperActivity>,
        clipe: File,
        modelo: String,
    ): EmVoo {
        val voo = EmVoo()
        cenario.onActivity { activity ->
            voo.job = activity.despacharOrtParaTeste(
                Uri.fromFile(clipe),
                modeloPedido = modelo,
                modeloEfetivoConsentido = modelo,
                aoTerminar = { resultado ->
                    voo.resultado = resultado
                    voo.pronto.countDown()
                },
            )
        }
        if (voo.job == null) {
            throw AssertionError("a porta da tela recusou o despacho de $modelo (sem job): ${voo.resultado}")
        }
        return voo
    }

    private fun despachar(
        cenario: ActivityScenario<WhisperActivity>,
        clipe: File,
        modelo: String,
    ): Desfecho {
        val voo = iniciarDespacho(cenario, clipe, modelo)
        val dono = voo.job ?: throw AssertionError("sem job admitido para $modelo")
        val terminal = voo.aguardarTerminal()
            ?: throw AssertionError("o job ${dono.jobId} de $modelo não publicou terminal (resultado=${voo.resultado})")
        return Desfecho(dono, terminal, voo.resultado)
    }

    private fun aguardarTelaLivre(
        cenario: ActivityScenario<WhisperActivity>,
        limiteMs: Long = 180_000L,
    ) {
        val limite = System.currentTimeMillis() + limiteMs
        while (System.currentTimeMillis() < limite) {
            var ocupado = true
            cenario.onActivity { ocupado = it.jobOrtDaTelaParaTeste() != null }
            if (!ocupado) return
            Thread.sleep(200L)
        }
        throw AssertionError("a tela continua com job ORT em voo depois de $limiteMs ms")
    }

    private fun recorte(celula: CelulaR134, rotulo: String): String {
        val texto = runCatching { celula.logcat.readText() }.getOrDefault("")
        val marcador = "R134-JOB-INICIO token=${celula.token} job=$rotulo"
        val de = texto.lastIndexOf(marcador)
        return if (de >= 0) texto.substring(de) else texto
    }

    /** Palavras da referência pré-registrada do corpus (`referencias.json`), ou -1. */
    private fun referenciaPalavras(clipe: File): Int {
        val arquivo = File(clipe.parentFile, "referencias.json")
        if (!arquivo.isFile) return -1
        val texto = runCatching {
            JSONObject(arquivo.readText()).optString(clipe.nameWithoutExtension)
        }.getOrDefault("")
        return if (texto.isBlank()) -1 else palavras(texto)
    }

    private fun palavras(texto: String): Int =
        texto.split(Regex("\\s+")).count { it.isNotBlank() }

    private fun chaveDeFalhas(identidade: String): String =
        WhisperNpuFalha.classificar(WhisperNpuFalha.Fase.ABRIR_GRAFO, null, identidade).chave

    private fun contador(chave: String): Int =
        ctx.getSharedPreferences(PREFS_ROTA, Context.MODE_PRIVATE).getInt(chave, 0)

    private companion object {
        const val PREFS_ROTA = "whisper_ort_htp"
    }
}
