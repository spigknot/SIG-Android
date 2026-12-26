package br.gov.sp.pcsp.launcher

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R133/T04 — FALHA ISOLADA do `small` e job `turbo` no MESMO processo (PJA110).
 *
 * A célula prova, numa única sessão de instrumentação:
 *
 * 1. **falha de PACOTE do `small`** pela porta do produto
 *    ([WhisperOrtHtpRota.registrarFalha] com fase `ABRIR_GRAFO`): a fábrica
 *    recusa com [WhisperOrtHtpRota.Recusa] TIPADA e o MESMO pedido é refeito na
 *    CPU (replay) com `SUCCESS`;
 * 2. **contador só daquela identidade**: `falhas:<identidade do small>` sobe
 *    exatamente 1 e as chaves do `turbo` e do runtime ficam intactas — o replay
 *    do mesmo pedido NÃO conta outra falha;
 * 3. **job `turbo` completo no MESMO processo**: `SUCCESS`, rótulo `NPU W8A16`,
 *    modelo efetivo do turbo, texto publicado — a falha do `small` não derruba a
 *    identidade do `turbo` (defeito da R129);
 * 4. **falha de RUNTIME simulada** (fase `CARREGAR_RUNTIME`) vai para a chave
 *    própria `falhas:runtime` e **não** incrementa `falhas:<modelo>` — as duas
 *    chaves são lidas e registradas no recibo.
 *
 * Ordem importa: o `turbo` roda ANTES da falha de runtime, porque runtime
 * compartilhado quebrado desliga a NPU de todos os modelos no processo (é o
 * contrato, não um defeito).
 */
class WhisperNpuR133FalhaTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private val modeloSmall = WhisperOrtModelCatalog.MODEL_SMALL
    private val modeloTurbo = WhisperOrtModelCatalog.MODEL

    /** Clipe pinado da R131 (20,94 s), o mesmo das células de capacidade/falha. */
    private val nomeClipe = "ptbr-test_1782"
    private val bytesClipe = 670_124L
    private val shaClipe = "dbebd378e4e17c333ae5e2faa2f92f47f8f985a73488a4e107e79e45586bce6e"

    @Test
    fun t04FalhaIsoladaDoSmallComoJobTurboNoMesmoProcesso() {
        val celula = CelulaR133("falha-isolada-small-turbo")
        WhisperOrtHtpRota.iniciar(ctx)
        val clipe = clipePinado(celula)
        val identidade = identidadeSmallOuFalhar()
        val versaoTurbo = turboPontaAPontaOuFalhar()
        val chaveModelo = chaveDeFalhas(identidade)
        val chaveRuntime = WhisperNpuFalha.CHAVE_RUNTIME
        val chaveTurbo = chaveDeFalhas(WhisperOrtHtpRota.identidadeTurboCompleta())
        val falhasAntes = contador(chaveModelo)
        val runtimeAntes = contador(chaveRuntime)
        val turboAntes = contador(chaveTurbo)

        celula.anotar("pre-registro", mapOf(
            "clipe" to clipe.name,
            "clipe_bytes" to clipe.length(),
            "clipe_sha256" to shaClipe,
            "modelo" to modeloSmall,
            "identidade_npu_small" to identidade,
            "modelo_turbo" to modeloTurbo,
            "identidade_turbo" to WhisperOrtHtpRota.identidadeTurboCompleta(),
            "pacote_turbo" to versaoTurbo,
            "chave_falhas_small" to chaveModelo,
            "chave_falhas_turbo" to chaveTurbo,
            "chave_falhas_runtime" to chaveRuntime,
            "falhas_small_antes" to falhasAntes,
            "falhas_turbo_antes" to turboAntes,
            "falhas_runtime_antes" to runtimeAntes,
            "ordem" to ("1) falha de pacote do small; 2) replay do mesmo pedido na CPU; "
                + "3) job turbo NPU W8A16 no mesmo processo; 4) falha de runtime na chave própria"),
        ))

        ActivityScenario.launch(WhisperActivity::class.java).use { cenario ->
            cenario.onActivity {
                it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            // O pacote ORT tem UM `active` por vez (`open` confere a identidade do
            // marcador contra o ponteiro), então cada modelo é ativado IMEDIATAMENTE
            // antes do despacho dele — exatamente como a tela faz ao trocar de modelo.
            celula.anotar("pacote-ort-small", mapOf("estado" to garantirOrt(modeloSmall)))

            // (1) falha de PACOTE do small pela porta do produto.
            var recusa: Throwable? = null
            celula.job("falha-pacote-small") {
                WhisperOrtHtpRota.registrarFalha(
                    "r133: falha de pacote simulada do small (fase ABRIR_GRAFO)",
                    identidade,
                    fase = WhisperNpuFalha.Fase.ABRIR_GRAFO,
                )
                // A recusa da fábrica é a porta REAL: o tipo e o motivo são a prova.
                recusa = runCatching {
                    WhisperOrtHtpRota.abrirSmall(modeloSmall, WhisperOrtSession.DEFAULT_THREADS)
                }.exceptionOrNull()
            }
            val falha = recusa
                ?: throw AssertionError("a fábrica do small NÃO recusou depois da falha registrada")
            val recusaTipada = falha as? WhisperOrtHtpRota.Recusa
                ?: throw AssertionError(
                    "a fábrica do small não recusou com o tipo TIPADO: " +
                        "${falha.javaClass.simpleName}: ${falha.message}",
                )
            assertTrue(
                "motivo estável da recusa: ${recusaTipada.motivo}",
                recusaTipada.motivo.contains("identidade desligada"),
            )
            assertEquals(
                "contador sobe só na identidade do small",
                falhasAntes + 1,
                contador(chaveModelo),
            )
            assertEquals("o turbo não é tocado pela falha do small", turboAntes, contador(chaveTurbo))
            assertEquals(
                "falha de grafo não vira falha de runtime",
                runtimeAntes,
                contador(chaveRuntime),
            )
            assertFalse("o runtime compartilhado não foi marcado", WhisperOrtHtpRota.runtimeQuebrado())
            assertEquals(
                "o small sai da HTP",
                WhisperOrtHtpAdmissao.ROTA_CPU,
                WhisperOrtHtpRota.rotaDoPedido(modeloSmall),
            )
            assertEquals(
                "o turbo continua admitido no MESMO processo",
                WhisperOrtHtpAdmissao.ROTA_HTP,
                WhisperOrtHtpRota.rotaDoPedido(modeloTurbo),
            )

            // (2) replay do MESMO pedido na CPU: o produto refaz sem contar de novo
            // e o texto é completo.
            aguardarTelaLivre(cenario)
            var replay: Desfecho? = null
            val janelaReplay = celula.job("replay-cpu-do-small-depois-da-falha") {
                // Pedido NPU: a rota do small já está desligada, então o próprio
                // produto resolve o pedido na CPU (rota do produto, não atalho).
                armar(WhisperSelectors.Hardware.NPU)
                replay = despachar(cenario, clipe, modeloSmall)
            }
            val terminalReplay = replay?.terminal
                ?: throw AssertionError("o replay do small não publicou terminal: ${replay?.resultado}")
            assertEquals("o replay do small precisa SUCCESS", "SUCCESS", terminalReplay.outcome)
            assertEquals("o replay do small roda na CPU", "CPU", terminalReplay.hardware)
            assertEquals("modelo efetivo do replay", modeloSmall, terminalReplay.model)
            assertTrue("o replay do small produz texto", terminalReplay.textBytes > 0)
            assertTrue(
                "a janela registra a rota pedida: ${janelaReplay.pedidas}",
                janelaReplay.pedidas.contains(WhisperOrtHtpAdmissao.ROTA_CPU),
            )
            assertEquals(
                "o replay não conta outra falha da identidade",
                falhasAntes + 1,
                contador(chaveModelo),
            )

            // (3) TURBO completo, no MESMO processo e depois da falha do small.
            aguardarTelaLivre(cenario)
            celula.anotar("pacote-ort-turbo", mapOf("estado" to garantirOrt(modeloTurbo)))
            var turbo: Desfecho? = null
            val janelaTurbo = celula.job("turbo-npu-w8a16-mesmo-processo") {
                armar(WhisperSelectors.Hardware.NPU)
                turbo = despachar(cenario, clipe, modeloTurbo)
            }
            val terminalTurbo = turbo?.terminal
                ?: throw AssertionError("o job turbo não publicou terminal: ${turbo?.resultado}")
            assertEquals("o job turbo precisa SUCCESS", "SUCCESS", terminalTurbo.outcome)
            assertEquals("rótulo do turbo: NPU W8A16", "NPU W8A16", terminalTurbo.hardware)
            assertEquals("modelo efetivo do turbo", modeloTurbo, terminalTurbo.model)
            assertTrue("o turbo produz texto", terminalTurbo.textBytes > 0)
            assertTrue(
                "a janela do turbo pediu a rota HTP: ${janelaTurbo.pedidas}",
                janelaTurbo.pedidas.contains(WhisperOrtHtpAdmissao.ROTA_HTP),
            )
            assertTrue(
                "a janela do turbo efetivou a rota HTP: ${janelaTurbo.efetivas}",
                janelaTurbo.efetivas.contains(WhisperOrtHtpAdmissao.ROTA_HTP),
            )
            assertEquals(
                "o turbo não herda a falha do small",
                falhasAntes + 1,
                contador(chaveModelo),
            )
            assertEquals(
                "o turbo não acumula falha própria",
                0,
                contador(chaveTurbo),
            )
            assertEquals(
                "sucesso do turbo não mexe no runtime",
                runtimeAntes,
                contador(chaveRuntime),
            )

            // (4) falha de RUNTIME simulada: chave PRÓPRIA, sem tocar falhas:<modelo>.
            celula.job("falha-runtime-chave-propria") {
                WhisperOrtHtpRota.registrarFalha(
                    "r133: falha de runtime simulada (fase CARREGAR_RUNTIME)",
                    identidade,
                    fase = WhisperNpuFalha.Fase.CARREGAR_RUNTIME,
                )
            }
            assertEquals(
                "runtime vai para a chave própria",
                runtimeAntes + 1,
                contador(chaveRuntime),
            )
            assertEquals(
                "runtime NÃO incrementa falhas:<small>",
                falhasAntes + 1,
                contador(chaveModelo),
            )
            assertTrue("runtime quebrado fica observável no processo", WhisperOrtHtpRota.runtimeQuebrado())

            // As DUAS chaves, uma ao lado da outra, no recibo.
            celula.anotar("chaves-de-falha", mapOf(
                "chave_modelo" to chaveModelo,
                "falhas_modelo_antes" to falhasAntes,
                "falhas_modelo_depois" to contador(chaveModelo),
                "chave_turbo" to chaveTurbo,
                "falhas_turbo_antes" to turboAntes,
                "falhas_turbo_depois" to contador(chaveTurbo),
                "chave_runtime" to chaveRuntime,
                "falhas_runtime_antes" to runtimeAntes,
                "falhas_runtime_depois" to contador(chaveRuntime),
                "runtime_quebrado" to WhisperOrtHtpRota.runtimeQuebrado(),
                "replay_small_outcome" to terminalReplay.outcome,
                "replay_small_hardware" to terminalReplay.hardware,
                "turbo_outcome" to terminalTurbo.outcome,
                "turbo_hardware" to terminalTurbo.hardware,
                "turbo_texto_sha" to terminalTurbo.textSha256,
            ))
            assertEquals(
                "a falha de pacote do small ficou só na identidade dela",
                falhasAntes + 1,
                contador(chaveModelo),
            )
        }
    }

    // ------------------------------------------------------------- infraestrutura

    /**
     * Clipe pinado da R130/R131 (procura nas duas pastas usadas pelas células).
     * Ausente ou com outro SHA → falha explícita.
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

    /** O job `turbo NPU W8A16` só é possível com o v3 ponta a ponta verificado. */
    private fun turboPontaAPontaOuFalhar(): String {
        val estado = runCatching { WhisperOrtNpuPacote.estado(ctx) }
            .getOrElse { WhisperOrtNpuPacote.Estado.Ausente("estado:${it.message}") }
        val pronto = estado as? WhisperOrtNpuPacote.Estado.Pronto
            ?: throw AssertionError("BLOQUEADO: pacote NPU do turbo não está Pronto — $estado")
        if (!pronto.manifesto.pontaAPonta) {
            throw AssertionError(
                "BLOQUEADO: o turbo tem de estar na v${WhisperOrtNpuPacote.VERSAO} ponta a ponta " +
                    "(versão instalada=${pronto.manifesto.versao})",
            )
        }
        return "${pronto.manifesto.versao} ${pronto.dir.name}"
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

    /** Despacha pelo caminho da TELA (mesmo método da produção) e espera o terminal. */
    private fun despachar(
        cenario: ActivityScenario<WhisperActivity>,
        clipe: File,
        modelo: String,
    ): Desfecho {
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
        val dono = voo.job
            ?: throw AssertionError("a porta da tela recusou o despacho de $modelo: ${voo.resultado}")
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

    /**
     * Chave PERSISTIDA do contador de falhas, pela classificação pública do produto
     * ([WhisperNpuFalha.classificar]) — a célula não deriva prefixo por conta própria.
     */
    private fun chaveDeFalhas(identidade: String): String =
        WhisperNpuFalha.classificar(WhisperNpuFalha.Fase.ABRIR_GRAFO, null, identidade).chave

    /**
     * Leitura do contador persistido.
     *
     * O NOME do arquivo de preferências (`whisper_ort_htp`) é constante privada de
     * [WhisperOrtHtpRota] e não tem getter público — a célula repete o nome aqui e
     * isso fica registrado no relatório da rodada. As CHAVES não são inventadas.
     */
    private fun contador(chave: String): Int =
        ctx.getSharedPreferences(PREFS_ROTA, Context.MODE_PRIVATE).getInt(chave, 0)

    private companion object {
        /** `WhisperOrtHtpRota.PREFS` (privado no objeto da rota). */
        const val PREFS_ROTA = "whisper_ort_htp"
    }
}
