package br.gov.sp.pcsp.launcher

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R133/T04 — CAPACIDADE 198/199/200 e CANCELAMENTO no PJA110 (SM8550).
 *
 * Cada `@Test` é UMA sessão de instrumentação; todo job abre e fecha com o
 * marcador de [CelulaR133] (token + PID) e leva recibo próprio.
 *
 * **Como o limite é provado (não só no seam).** O contrato 198/199/200 é do cache
 * self do decoder (199 posições de passado, máscara de 200). A célula abre o
 * backend REAL do `small` pela fábrica do produto ([WhisperOrtHtpRota.abrirSmall],
 * a mesma que a rota usa em `abrirPorModelo`) e dirige as posições uma a uma:
 * 198 é o último passo que roda, 199 é o limite que o backend recusa com
 * [WhisperOrtCapacidadeExcedida] (`limite:199`) — nunca com [WhisperOrtHtpFalha] —
 * e 200 não é posição de cache: só existe em JANELA NOVA, provada pelo `start()`
 * que reinicia a posição. O correspondente puro é [WhisperNpuModelos.posicaoCache].
 *
 * **Replay na CPU do MESMO pedido.** O pedido real (clipe pinado da R130/R131,
 * modelo `small`) é despachado pelo caminho da tela
 * ([WhisperActivity.despacharOrtParaTeste]) e o MESMO pedido é refeito na rota
 * CPU. A contagem de palavras/bytes do replay tem de ser IGUAL à do primeiro
 * texto: replay truncado ou duplicado falha aqui. Quando o produtor refizer o
 * pedido sozinho por limite de cache (`replay=limite:...` no log), a célula
 * confere a mesma igualdade contra o primeiro texto e registra o motivo.
 *
 * **Cancelamento.** Em voo e antes de qualquer replay: o terminal tem de sair
 * `CANCELLED`, não pode aparecer `SUCCESS` tardio (terminal único e imutável) e o
 * contador persistido de falhas — `falhas:<identidade>` e `falhas:runtime` — tem
 * de ficar IGUAL: cancelamento não é falha de rota e não pode chamar
 * [WhisperOrtHtpRota.registrarFalha].
 */
class WhisperNpuR133CapacidadeTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private val modeloSmall = WhisperOrtModelCatalog.MODEL_SMALL

    /** Clipe pinado da R131 (o mais longo do corpus): 20,94 s, cabe na janela de 30 s. */
    private val nomeClipe = "ptbr-test_1782"
    private val bytesClipe = 670_124L
    private val shaClipe = "dbebd378e4e17c333ae5e2faa2f92f47f8f985a73488a4e107e79e45586bce6e"

    // ---------------------------------------------------------------- sessão 1

    @Test
    fun t04Capacidade198Limite199Controle200ComReplayCpu() {
        val celula = CelulaR133("capacidade-198-199-200")
        WhisperOrtHtpRota.iniciar(ctx)
        val clipe = clipePinado(celula)
        val leitura = WhisperOrtWav.ler(clipe.readBytes())
        val pcm = leitura as? WhisperOrtWav.Leitura.Pcm
            ?: throw AssertionError("BLOQUEADO: o clipe pinado não é PCM 16 kHz mono: $leitura")
        val identidade = identidadeSmallOuFalhar()
        val chaveModelo = chaveDeFalhas(identidade)
        val falhasAntes = contador(chaveModelo)
        val runtimeAntes = contador(WhisperNpuFalha.CHAVE_RUNTIME)
        val quant = pacoteSmallOuFalhar().quantizado

        // Pré-registro ANTES do primeiro job: áudio (SHA/duração/VAD/energia),
        // referência CPU do corpus e o contrato 198/199/200.
        celula.anotar("pre-registro", mapOf(
            "clipe" to clipe.name,
            "clipe_origem" to (clipe.parentFile?.name ?: "-"),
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

        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            cenario.onActivity {
                it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            // ---------- parte 1: posições no backend REAL do modelo ----------
            val pequeno = abrirBackendSmall()
            var passosAte198 = 0
            var falha199: Throwable? = null
            try {
                // Janela de 30 s (80 bins × 3000 quadros) com áudio sintético: a
                // prova aqui é das POSIÇÕES do cache, não do texto (o texto é
                // provado abaixo, com o áudio real no caminho da tela).
                val mel = FloatArray(quant.melBins * 3000) { i ->
                    (-0.6f + 0.4f * kotlin.math.sin(i / 97.0).toFloat())
                }
                val prompt = intArrayOf(50257, 50258, 50265)
                val abertura = pequeno.start(pequeno.encode(mel), prompt)
                assertEquals("logits da abertura do small", quant.vocab, abertura.size)

                var ultimo = abertura
                val janela198 = celula.job("posicao-198-valida") {
                    // O prompt consome 3 posições; os passos gerados vão da
                    // posição 3 até a 198 (última válida) — 196 passos.
                    while (consumidos(pequeno) <= WhisperNpuModelos.ULTIMA_POSICAO_VALIDA) {
                        ultimo = pequeno.step(escolher(ultimo, passosAte198))
                        passosAte198 += 1
                    }
                }
                assertEquals("196 passos gerados na janela (posições 3..198)", 196, passosAte198)
                assertEquals(
                    "posição 198 consumida: 199 posições no cache",
                    WhisperNpuModelos.POSICOES_PASSADO,
                    consumidos(pequeno),
                )
                assertNull("nenhuma interrupção por capacidade até a posição 198", pequeno.motivoCapacidade)
                assertTrue("janela do logcat existe", janela198.linhasLogcat > 0)

                val janela199 = celula.job("posicao-199-limite") {
                    falha199 = runCatching { pequeno.step(escolher(ultimo, passosAte198)) }.exceptionOrNull()
                }
                val capacidade = falha199 as? WhisperOrtCapacidadeExcedida
                    ?: throw AssertionError(
                        "a posição 199 do cache self do small não recusou como CAPACIDADE: " +
                            (falha199?.javaClass?.simpleName ?: "nenhuma exceção"),
                    )
                assertFalse("capacidade não é subclasse de HTP", capacidade is WhisperOrtHtpFalha)
                assertTrue(
                    "motivo estável do limite: ${capacidade.motivo}",
                    capacidade.motivo.startsWith("limite:199"),
                )
                assertEquals("motivo registrado no backend", "limite:199", pequeno.motivoCapacidade)
                assertTrue("janela do logcat do limite", janela199.linhasLogcat > 0)

                // 200 = controle: NÃO é posição do cache; a única leitura correta é
                // JANELA NOVA. Se a posição não tivesse reiniciado, o `step` abaixo
                // cairia na mesma capacidade do 199.
                var passosJanelaNova = 0
                celula.job("posicao-200-janela-nova") {
                    val logits = pequeno.start(pequeno.encode(mel), prompt)
                    assertEquals("logits da janela nova", quant.vocab, logits.size)
                    val primeiro = pequeno.step(escolher(logits, 0))
                    assertEquals("logits do primeiro passo da janela nova", quant.vocab, primeiro.size)
                    passosJanelaNova += 1
                }
                assertEquals("uma janela nova foi aberta", 2, pequeno.janelas)
                assertEquals("um passo aceito na janela nova", 1, passosJanelaNova)
                assertEquals(
                    "o motivo do limite continua registrado",
                    "limite:199",
                    pequeno.motivoCapacidade,
                )
                assertEquals(
                    "200 é FORA do cache (janela nova)",
                    WhisperNpuModelos.Posicao.FORA_DO_CACHE,
                    WhisperNpuModelos.posicaoCache(200),
                )
                assertEquals(
                    "199 é o LIMITE",
                    WhisperNpuModelos.Posicao.LIMITE,
                    WhisperNpuModelos.posicaoCache(199),
                )
                assertEquals(
                    "198 é a última VALIDA",
                    WhisperNpuModelos.Posicao.VALIDA,
                    WhisperNpuModelos.posicaoCache(198),
                )
            } finally {
                runCatching { pequeno.close() }
            }

            // Capacidade NÃO é falha: nenhum contador pode ter mudado.
            celula.anotar("contador-capacidade", mapOf(
                "chave_modelo" to chaveModelo,
                "falhas_modelo_antes" to falhasAntes,
                "falhas_modelo_depois" to contador(chaveModelo),
                "chave_runtime" to WhisperNpuFalha.CHAVE_RUNTIME,
                "falhas_runtime_antes" to runtimeAntes,
                "falhas_runtime_depois" to contador(WhisperNpuFalha.CHAVE_RUNTIME),
            ))
            assertEquals(
                "limite de cache não conta falha da identidade",
                falhasAntes,
                contador(chaveModelo),
            )
            assertEquals(
                "limite de cache não conta falha de runtime",
                runtimeAntes,
                contador(WhisperNpuFalha.CHAVE_RUNTIME),
            )

            // ---------- parte 2: pedido real e replay na CPU ----------
            celula.anotar("pacote-ort-small", mapOf("estado" to garantirOrt(modeloSmall)))
            val rotaSmall = WhisperOrtHtpRota.rotaDoPedido(modeloSmall)
            if (rotaSmall != WhisperOrtHtpAdmissao.ROTA_HTP) {
                throw AssertionError(
                    "BLOQUEADO: a rota do small não é HTP ($rotaSmall) motivo=${WhisperOrtHtpRota.motivoRota()}",
                )
            }

            aguardarTelaLivre(cenario)
            var primeiro: Desfecho? = null
            val janelaPrimeiro = celula.job("referencia-cpu-primeiro") {
                armar(WhisperSelectors.Hardware.CPU)
                primeiro = despachar(cenario, clipe, modeloSmall)
            }
            val terminalPrimeiro = primeiro?.terminal
                ?: throw AssertionError("a referência CPU não publicou terminal: ${primeiro?.resultado}")
            assertEquals("a referência CPU precisa SUCCESS", "SUCCESS", terminalPrimeiro.outcome)
            assertEquals("rótulo honesto da referência", "CPU", terminalPrimeiro.hardware)
            assertEquals("modelo efetivo da referência", modeloSmall, terminalPrimeiro.model)
            val palavrasPrimeiro = palavras(terminalPrimeiro.text)
            assertTrue("a referência CPU precisa produzir texto", palavrasPrimeiro > 0)
            assertTrue(
                "a janela da referência registra a rota pedida: ${janelaPrimeiro.pedidas}",
                janelaPrimeiro.pedidas.contains(WhisperOrtHtpAdmissao.ROTA_CPU),
            )

            aguardarTelaLivre(cenario)
            var npu: Desfecho? = null
            val janelaNpu = celula.job("pedido-npu-do-mesmo-clipe") {
                armar(WhisperSelectors.Hardware.NPU)
                npu = despachar(cenario, clipe, modeloSmall)
            }
            val terminalNpu = npu?.terminal
                ?: throw AssertionError("o pedido NPU não publicou terminal: ${npu?.resultado}")
            assertEquals("o pedido NPU precisa SUCCESS", "SUCCESS", terminalNpu.outcome)
            assertEquals("modelo efetivo do pedido NPU", modeloSmall, terminalNpu.model)
            val motivoReplay = Regex("replay=([^\\s]+)").find(recorte(celula, "pedido-npu-do-mesmo-clipe"))
                ?.groupValues?.get(1) ?: "-"
            val palavrasNpu = palavras(terminalNpu.text)
            val rodouNaCpu = terminalNpu.hardware == "CPU"
            celula.anotar("desfecho-npu", mapOf(
                "hardware" to terminalNpu.hardware,
                "rota_pedida_log" to janelaNpu.pedidas.joinToString("|"),
                "rota_efetiva_log" to janelaNpu.efetivas.joinToString("|"),
                "replay" to motivoReplay,
                "palavras" to palavrasNpu,
                "bytes" to terminalNpu.textBytes,
                "palavras_primeiro" to palavrasPrimeiro,
                "bytes_primeiro" to terminalPrimeiro.textBytes,
                "replay_na_cpu" to (rodouNaCpu && motivoReplay.startsWith("limite:")),
            ))
            if (rodouNaCpu) {
                // Replay do MESMO pedido na CPU (por limite do produtor ou pela
                // rota): o texto tem de ser o do primeiro, sem truncar/duplicar.
                assertEquals(
                    "o replay na CPU do MESMO pedido não trunca nem duplica",
                    palavrasPrimeiro,
                    palavrasNpu,
                )
                assertEquals(
                    "bytes do texto do replay",
                    terminalPrimeiro.textBytes,
                    terminalNpu.textBytes,
                )
            } else {
                // A NPU aguentou o clipe inteiro: o limite de 199 não é atingido
                // por 20,94 s de fala (a prova física do limite são as posições
                // acima). Aqui vale o portão de paridade da R130.
                assertEquals("rótulo da rota NPU do small", "NPU W8A16", terminalNpu.hardware)
                val razao = palavrasNpu.toDouble() / palavrasPrimeiro
                assertTrue("paridade NPU/CPU ≥ 0,80 (portão R130): $razao", razao >= 0.80)
                assertTrue("excesso NPU/CPU ≤ 1,25 (portão R130): $razao", razao <= 1.25)
            }

            aguardarTelaLivre(cenario)
            var replay: Desfecho? = null
            celula.job("replay-cpu-mesmo-pedido") {
                armar(WhisperSelectors.Hardware.CPU)
                replay = despachar(cenario, clipe, modeloSmall)
            }
            val terminalReplay = replay?.terminal
                ?: throw AssertionError("o replay CPU não publicou terminal: ${replay?.resultado}")
            assertEquals("o replay CPU precisa SUCCESS", "SUCCESS", terminalReplay.outcome)
            assertEquals("rótulo do replay", "CPU", terminalReplay.hardware)
            assertEquals(
                "replay do MESMO pedido: mesma contagem de palavras do primeiro",
                palavrasPrimeiro,
                palavras(terminalReplay.text),
            )
            assertEquals(
                "replay do MESMO pedido: mesmos bytes do primeiro",
                terminalPrimeiro.textBytes,
                terminalReplay.textBytes,
            )
            celula.anotar("replay-cpu", mapOf(
                "motivo" to ("mesmo pedido (" + clipe.name + ") refeito na rota CPU depois da prova "
                    + "física do limite 199 no backend do modelo; igualdade exigida contra o primeiro texto"),
                "primeiro_palavras" to palavrasPrimeiro,
                "replay_palavras" to palavras(terminalReplay.text),
                "primeiro_bytes" to terminalPrimeiro.textBytes,
                "replay_bytes" to terminalReplay.textBytes,
                "primeiro_texto_sha" to terminalPrimeiro.textSha256,
                "replay_texto_sha" to terminalReplay.textSha256,
                "replay_job" to terminalReplay.jobId,
                "primeiro_job" to terminalPrimeiro.jobId,
            ))
            assertEquals(
                "o replay não contou falha da identidade",
                falhasAntes,
                contador(chaveModelo),
            )
        }
    }

    // ---------------------------------------------------------------- sessão 2

    @Test
    fun t04CancelamentoEmVooEAntesDoReplay() {
        val celula = CelulaR133("cancelamento-em-voo-antes-do-replay")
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

            // (0) o primeiro texto do MESMO pedido, sem cancelamento: é a régua
            // do replay que vem depois do cancelamento.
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

            // (1) CANCELAMENTO EM VOO: o pedido é cancelado logo depois de ser
            // admitido, enquanto o job roda.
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
            // Nada tardio: o terminal é único e imutável; um SUCCESS posterior
            // teria de substituí-lo (o que o contrato da admissão proíbe).
            Thread.sleep(5_000L)
            val depoisDeVoo = WhisperOrtRoute.terminalDe(jobEmVoo)
            assertEquals("terminal único: nada tardio sobrescreve", t1, depoisDeVoo)
            assertEquals("nenhum SUCCESS tardio", "CANCELLED", depoisDeVoo?.outcome)
            val janelaVoo = recorte(celula, "cancelamento-em-voo")
            assertFalse(
                "cancelar não desliga a rota (registrarFalha não foi chamado)",
                janelaVoo.contains("rota=htp DESLIGADA"),
            )
            assertFalse(
                "job cancelado não publica desfecho de rota (nenhum replay/Done)",
                janelaVoo.contains("ort-rota efetiva="),
            )

            // (2) CANCELAMENTO ANTES DO REPLAY: cancelado em voo e, depois do
            // terminal, um pedido ATRASADO de cancelamento não pode marcar a
            // próxima tentativa (é o que impede o replay de nascer já cancelado
            // — ou de rodar depois de cancelado).
            aguardarTelaLivre(cenario)
            var aceitoAntes = false
            var atrasadoRecusado = true
            var terminalAntes: WhisperOrtAdmission.Terminal? = null
            celula.job("cancelamento-antes-do-replay") {
                armar(WhisperSelectors.Hardware.NPU)
                val voo = iniciarDespacho(cenario, clipe, modeloSmall)
                aceitoAntes = WhisperOrtRoute.cancelar(voo.job)
                terminalAntes = voo.aguardarTerminal()
                // Pedido atrasado: o job já não é o corrente.
                atrasadoRecusado = !WhisperOrtRoute.cancelar(voo.job)
            }
            assertTrue("a porta do produto aceitou o cancelamento", aceitoAntes)
            val t2 = terminalAntes ?: throw AssertionError("job cancelado ficou sem terminal")
            assertEquals("cancelamento termina CANCELLED", "CANCELLED", t2.outcome)
            assertTrue("cancelado é parcial por definição", t2.partial)
            assertTrue("pedido atrasado de cancelamento é recusado", atrasadoRecusado)
            val janelaAntes = recorte(celula, "cancelamento-antes-do-replay")
            assertFalse(
                "nenhum replay foi iniciado depois do cancelamento",
                janelaAntes.contains("ort-rota efetiva="),
            )
            assertFalse(
                "cancelamento não chamou registrarFalha",
                janelaAntes.contains("rota=htp DESLIGADA"),
            )

            // (3) o MESMO pedido refeito depois dos cancelamentos: texto completo,
            // igual ao primeiro — o cancelamento não deixa texto pela metade nem
            // duplicado para a tentativa seguinte.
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
            assertEquals(
                "replay do MESMO pedido: mesma contagem de palavras",
                palavrasRef,
                palavras(terminalReplay.text),
            )
            assertEquals(
                "replay do MESMO pedido: mesmos bytes",
                terminalRef.textBytes,
                terminalReplay.textBytes,
            )

            celula.anotar("cancelamento", mapOf(
                "job_em_voo" to jobEmVoo.jobId,
                "outcome_em_voo" to t1.outcome,
                "parcial_em_voo" to t1.partial,
                "texto_bytes_em_voo" to t1.textBytes,
                "outcome_antes_replay" to t2.outcome,
                "parcial_antes_replay" to t2.partial,
                "texto_bytes_antes_replay" to t2.textBytes,
                "cancelamento_atrasado_recusado" to atrasadoRecusado,
                "palavras_replay" to palavras(terminalReplay.text),
                "palavras_primeiro" to palavrasRef,
                "texto_sha_replay" to terminalReplay.textSha256,
                "texto_sha_primeiro" to terminalRef.textSha256,
                "chave_modelo" to chaveModelo,
                "falhas_modelo_antes" to falhasAntes,
                "falhas_modelo_depois" to contador(chaveModelo),
                "chave_runtime" to WhisperNpuFalha.CHAVE_RUNTIME,
                "falhas_runtime_antes" to runtimeAntes,
                "falhas_runtime_depois" to contador(WhisperNpuFalha.CHAVE_RUNTIME),
            ))
            assertEquals(
                "cancelamento não mexeu no contador da identidade",
                falhasAntes,
                contador(chaveModelo),
            )
            assertEquals(
                "cancelamento não mexeu no contador de runtime",
                runtimeAntes,
                contador(WhisperNpuFalha.CHAVE_RUNTIME),
            )
        }
    }

    // ------------------------------------------------------------- infraestrutura

    /**
     * Clipe pinado da R130/R131, procurado nas duas pastas que as células usaram.
     * Ausente ou com SHA diferente → falha explícita (nunca retorno verde).
     */
    private fun clipePinado(celula: CelulaR133): File {
        val pastas = listOf("r131-fixtures", "r130-fixtures")
            .map { File(ctx.getExternalFilesDir(null), it) }
        val arquivo = pastas.map { File(it, "$nomeClipe.wav") }.firstOrNull { it.isFile }
            ?: throw AssertionError(
                "BLOQUEADO: $nomeClipe.wav ausente em " + pastas.joinToString("; ") { it.path },
            )
        assertEquals("bytes do clipe pinado ($nomeClipe)", bytesClipe, arquivo.length())
        assertEquals("SHA-256 do clipe pinado ($nomeClipe)", shaClipe, celula.sha256(arquivo))
        return arquivo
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

    /**
     * Pacote ORT do modelo ativado pela porta do produto (o despacho da tela exige
     * o pacote do MODELO EFETIVO pronto). Sem pacote íntegro em disco → BLOQUEADO.
     */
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
            throw AssertionError(
                "BLOQUEADO: pacote ORT de $modelo não está pronto ($estado); ativação=$ativacao",
            )
        }
        return "${estado.versionKey} ativacao=$ativacao"
    }

    /** Preferência lida pelo seletor compartilhado, como a tela grava. */
    private fun armar(hardware: WhisperSelectors.Hardware) {
        ctx.getSharedPreferences("whisper", Context.MODE_PRIVATE)
            .edit().putString("ort_hardware", hardware.name).commit()
    }

    /** Job admitido e em voo: o terminal é lido pela porta da rota. */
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

    /** Despacha pelo caminho da TELA e NÃO espera: devolve o job em voo. */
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

    /** Despacha e espera o terminal do MESMO job. */
    private fun despachar(
        cenario: ActivityScenario<WhisperActivity>,
        clipe: File,
        modelo: String,
    ): Desfecho {
        val voo = iniciarDespacho(cenario, clipe, modelo)
        val dono = voo.job ?: throw AssertionError("sem job admitido para $modelo")
        val terminal = voo.aguardarTerminal()
            ?: throw AssertionError(
                "o job ${dono.jobId} de $modelo não publicou terminal (resultado=${voo.resultado})",
            )
        return Desfecho(dono, terminal, voo.resultado)
    }

    /** A tela recusa despacho enquanto houver job em voo: espera a porta livre. */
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

    /** Recorte do logcat da sessão a partir do marcador de início do job. */
    private fun recorte(celula: CelulaR133, rotulo: String): String {
        val texto = runCatching { celula.logcat.readText() }.getOrDefault("")
        val marcador = "R133-JOB-INICIO token=${celula.token} job=$rotulo"
        val de = texto.lastIndexOf(marcador)
        return if (de >= 0) texto.substring(de) else texto
    }

    private fun palavras(texto: String): Int =
        texto.split(Regex("\\s+")).count { it.isNotBlank() }

    /**
     * Chave PERSISTIDA do contador de falhas da identidade.
     *
     * Vem da classificação pública do produto ([WhisperNpuFalha.classificar]); a
     * célula não deriva prefixo por conta própria.
     */
    private fun chaveDeFalhas(identidade: String): String =
        WhisperNpuFalha.classificar(WhisperNpuFalha.Fase.ABRIR_GRAFO, null, identidade).chave

    /**
     * Leitura do contador persistido.
     *
     * O NOME do arquivo de preferências (`whisper_ort_htp`) é constante privada de
     * [WhisperOrtHtpRota] e não tem getter público — a célula repete o nome aqui, e
     * isso fica registrado no relatório da rodada. As CHAVES não são inventadas.
     */
    private fun contador(chave: String): Int =
        ctx.getSharedPreferences(PREFS_ROTA, Context.MODE_PRIVATE).getInt(chave, 0)

    private companion object {
        /** `WhisperOrtHtpRota.PREFS` (privado no objeto da rota). */
        const val PREFS_ROTA = "whisper_ort_htp"
    }
}
