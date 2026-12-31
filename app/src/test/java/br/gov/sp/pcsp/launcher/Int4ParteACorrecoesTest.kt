package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-4 §2 — testes vermelhos no commit base `64c00a8a1` para os itens 1, 2, 3
 * e 8 (correções do microfone remoto, refazer na CPU durante a conclusão,
 * cancelamento do refazer e abertura em instalação sem `SIG/Nomes`).
 *
 * Itens 4 a 7 (diálogo de rota, Streaming emulado, indicador de conclusão e
 * textos) são provados por captura no emulador; o comportamento novo dos
 * seams entra em `Int4ParteAPolicyTest`.
 */
class Int4ParteACorrecoesTest {

    private fun root() = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private fun launcherFile(name: String) =
        File(root(), "java/br/gov/sp/pcsp/launcher/$name").readText()

    private fun bodyOf(src: String, startMarker: String, endMarker: String): String {
        val i = src.indexOf(startMarker)
        assertTrue("marcador inicial ausente: $startMarker", i >= 0)
        val rest = src.substring(i + startMarker.length)
        val j = rest.indexOf(endMarker)
        return if (j >= 0) rest.substring(0, j) else rest
    }

    @Test
    fun item1_cancelarDaConclusaoExisteNoWhisperLocalENoLiveDoServidorLocal() {
        val src = launcherFile("RemoteSttActivity.kt")
        val stop = bodyOf(src, "private fun stopLiveMicTranscription(", "private fun resetLiveMicButtons(")
        assertFalse(
            "o fluxo remoto (WebSocket) não pode trocar o microfone vermelho por um Cancelar de conclusão",
            stop.contains("showConclusionCancelButton("),
        )
        // INT-35 §2.3: no ao vivo pelo servidor local (Granite/Nemotron) o
        // Parar espera os definitivos pendentes e o Cancelar precisa funcionar
        // nessa conclusão. A invariante "só o Whisper local" da INT-4 passa a
        // valer para os dois caminhos, não para o remoto/WebSocket.
        val calls = Regex("""(?<!fun )showConclusionCancelButton\(\)""").findAll(src).count()
        assertEqualsPrint(
            "o Cancelar da conclusão existe no Whisper local e no ao vivo pelo servidor local (chamadas=$calls)",
            2, calls,
        )
        val stopLocal = bodyOf(src, "private fun stopLocalLiveMicTranscription(", "private fun whisperLiveSink(")
        assertTrue(
            "o Cancelar da conclusão continua no Whisper local",
            stopLocal.contains("showConclusionCancelButton()"),
        )
        val stopServer = bodyOf(src, "private fun stopLiveServerLive(", "private fun cancelLiveServerFinalization(")
        assertTrue(
            "INT-35: o ao vivo pelo servidor local mostra o Cancelar na conclusão",
            stopServer.contains("showConclusionCancelButton()"),
        )
        assertTrue(
            "INT-35: o Cancelar da conclusão do servidor local cancela de verdade",
            stopServer.contains("if (!generateDefinitive) cancelLiveServerFinalization(session)"),
        )
    }

    private fun assertEqualsPrint(message: String, expected: Int, actual: Int) {
        assertTrue("$message: esperado=$expected atual=$actual", expected == actual)
    }

    @Test
    fun item2_refazerPedidoNaConclusaoNaoSePerde() {
        val src = launcherFile("RemoteSttActivity.kt")
        val stopLocal = bodyOf(src, "private fun stopLocalLiveMicTranscription(", "private fun whisperLiveSink(")
        val conclusion = bodyOf(stopLocal, "if (liveFinalizing) {", "return")
        assertTrue(
            "cancelar a conclusão com refazer pedido precisa preservar o refazer",
            conclusion.contains("pendingWhisperCpuFileRoute"),
        )
        assertTrue(
            "o pedido de refazer durante a conclusão vira caminho não definitivo",
            conclusion.contains("localLiveDefinitive = false"),
        )
        val finalize = bodyOf(src, "private fun finalizeLocalLiveWhisper(", "private fun handleWhisperRouteFailure(")
        assertTrue("o finalize continua chamando o refazer por arquivo", finalize.contains("startWhisperRedFileRetry("))
    }

    @Test
    fun item3_refazerDoMicrofoneVermelhoPodeSerCancelado() {
        val src = launcherFile("RemoteSttActivity.kt")
        val retry = bodyOf(src, "private fun startWhisperRedFileRetry(", "private fun offerWhiteWhisperCpuRetry(")
        assertFalse(
            "o refazer não pode ignorar cancelamento com lambda fixo { false }",
            retry.contains("{ false }"),
        )
        val cancel = bodyOf(src, "private fun cancelTranscription(", "private fun setProcessing(")
        assertTrue("cancelar a tarefa precisa sinalizar o refazer", cancel.contains("redRetryCancel"))
        val onDestroy = bodyOf(src, "override fun onDestroy()", "private fun hasRunningTaskForExit(")
        assertTrue("sair da tela precisa interromper o refazer", onDestroy.contains("redRetryCancel"))
    }

    @Test
    fun item8_ensureDefaultNaoDerrubaEmInstalacaoNova() {
        val src = launcherFile("NameDatabaseStore.kt")
        val ensure = bodyOf(src, "fun ensureDefault(", "fun load(")
        assertTrue(
            "ensureDefault precisa tolerar falha de gravação sem derrubar o app",
            ensure.contains("try") || ensure.contains("runCatching"),
        )
        val load = bodyOf(src, "fun load(", "fun namesFile(")
        assertTrue(
            "load precisa tolerar o arquivo ausente quando não dá para gravar",
            load.contains("exists()") || load.contains("isFile") || load.contains("runCatching"),
        )
    }
}
