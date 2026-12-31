package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-36 — contrato de fonte dos itens 3, 4, 5 e 6 na Activity, no mesmo
 * estilo de [Int4ParteACorrecoesTest]: a regra que toca Android/UI (áudio do
 * refino, botão, thread principal, dreno do AudioRecord, aviso na tela) é
 * conferida no texto do fonte e, em seguida, provada no aparelho pela matriz
 * da INT-36 (replay, microfone real com caixa de som e falhas simuladas).
 *
 * Escrito ANTES da correção: contra o commit `4597e8ee4` estes testes falham.
 */
class Int36LiveServerContractTest {

    private fun activitySource(): String {
        val f = listOf(
            File("src/main/java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt"),
            File("app/src/main/java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt"),
        ).first { it.isFile }
        return f.readText()
    }

    private fun bodyOf(src: String, startMarker: String, endMarker: String): String {
        val i = src.indexOf(startMarker)
        assertTrue("marcador inicial ausente: $startMarker", i >= 0)
        val rest = src.substring(i + startMarker.length)
        val j = rest.indexOf(endMarker)
        assertTrue("marcador final ausente: $endMarker (depois de $startMarker)", j >= 0)
        return rest.substring(0, j)
    }

    @Test
    fun item3_cancelarNaConclusaoPreservaAudioERefino() {
        val src = activitySource()
        val cancel = bodyOf(
            src,
            "private fun cancelLiveServerFinalization(",
            "private fun onLiveServerConcluded(",
        )
        assertFalse(
            "INT-36 §2.3: cancelar na conclusão não pode apagar a gravação (resetRedAudio)",
            cancel.contains("resetRedAudio()"),
        )
        assertTrue(
            "INT-36 §2.3: cancelar na conclusão mantém o áudio e oferece o refino",
            cancel.contains("offerRefinement(redAudio"),
        )
        assertTrue(
            "INT-36 §2.3: o estado puro marca os trechos pendentes com o intervalo",
            cancel.contains("session.cancel()"),
        )
        // Fechar a tela continua como hoje (apaga o áudio).
        val destroy = bodyOf(src, "override fun onDestroy() {", "private fun hasRunningTaskForExit(")
        assertTrue(destroy.contains("stopLiveMicTranscription(generateDefinitive = false)"))
        assertTrue(destroy.contains("resetRedAudio()"))
    }

    @Test
    fun item4_erroDoMicrofoneConcluiComOAudioJaGravadoEAvisa() {
        val src = activitySource()
        val loop = bodyOf(src, "private fun runLiveMicLoop(", "private fun runLiveServerReplayLoop(")
        assertTrue(
            "INT-36 §2.4: erro do microfone registra a falha para a tela",
            loop.contains("liveServerMicFailed = true"),
        )
        assertTrue(
            "INT-36 §2.4: erro do microfone conclui como um Parar (generateDefinitive = true)",
            loop.contains("stopLiveMicTranscription(generateDefinitive = true)"),
        )
        assertFalse(
            "INT-36 §2.4: o erro do microfone não pode mais descartar a sessão",
            loop.contains("stopLiveMicTranscription(generateDefinitive = false)"),
        )
        val concluded = bodyOf(src, "private fun onLiveServerConcluded(", "private fun buildMultipartBody(")
        assertTrue(
            "INT-36 §2.4: a conclusão diz na tela que o microfone falhou",
            concluded.contains("liveServerMicFailed") && concluded.contains("LIVE_SERVER_MIC_FAILED"),
        )
        // Refinar depois do erro: o Parar do erro oferece o refino.
        val stop = bodyOf(src, "private fun stopLiveServerLive(", "private fun cancelLiveServerFinalization(")
        assertTrue(
            "INT-36 §2.4/§2.3: Parar (inclusive o erro do microfone) e Cancelar oferecem o refino",
            stop.contains("offerRefinement("),
        )
    }

    @Test
    fun item5_pararDrenaOHowQueFoiCapturadoComLimiteDe500MsForaDaThreadPrincipal() {
        val src = activitySource()
        assertTrue(
            "INT-36 §2.5: o limite de espera do dreno é 500 ms",
            src.contains("LIVE_SERVER_STOP_DRAIN_TIMEOUT_MS = 500L"),
        )
        val stop = bodyOf(src, "private fun stopLiveServerLive(", "private fun cancelLiveServerFinalization(")
        assertTrue(
            "INT-36 §2.5: a thread de finalização espera a captura terminar (join limitado)",
            stop.contains("join(LIVE_SERVER_STOP_DRAIN_TIMEOUT_MS)"),
        )
        val threadAt = stop.indexOf("Thread {")
        val stopAt = stop.indexOf("session.stop()")
        assertTrue("INT-36 §2.5: session.stop() só fecha o último trecho na thread de finalização", threadAt >= 0 && stopAt > threadAt)
        val firstStopAt = Regex("""session\.stop\(\)""").find(stop)!!.range.first
        assertTrue(
            "INT-36 §2.5: o fechamento não pode ser síncrono na thread principal",
            firstStopAt > threadAt,
        )
        // O laço do microfone para a captura, drena o que o AudioRecord ainda tem e entrega
        // na sessão e no áudio do refino antes de sair.
        val loop = bodyOf(src, "private fun runLiveMicLoop(", "private fun runLiveServerReplayLoop(")
        assertTrue("INT-36 §2.5: lê o buffer sem bloquear no dreno", loop.contains("READ_NON_BLOCKING"))
        assertTrue("INT-36 §2.5: o dreno entrega na sessão e no áudio do refino", loop.contains("drainLiveServerMicBuffer"))
        val drain = bodyOf(src, "private fun deliverLiveServerPcm(", "private fun runLiveServerReplayLoop(")
        assertTrue("INT-36 §2.5: o dreno entrega no áudio do refino", drain.contains("capture?.append("))
        assertTrue("INT-36 §2.5: o dreno entrega na sessão", drain.contains("session.feed("))
    }

    @Test
    fun item6_doisDefinitivosSemConexaoAvisamNaTelaDuranteAGravacao() {
        val src = activitySource()
        val upload = bodyOf(src, "private fun runLiveServerUpload(", "private fun sendLiveServerUpload(")
        assertTrue(
            "INT-36 §2.6: falha de conexão é classificada à parte (IOException)",
            upload.contains("isLiveServerConnectionFailure(") && upload.contains("ConnectionFailure"),
        )
        val display = bodyOf(src, "private fun applyLiveServerDisplay(", "private fun dispatchLiveServerUpload(")
        assertTrue(
            "INT-36 §2.6: o aviso de conexão aparece na tela durante a gravação",
            display.contains("connectionWarning") && display.contains("LIVE_SERVER_CONNECTION_WARNING"),
        )
        assertTrue(
            "INT-36 §2.6: o aviso é um texto fixo e claro",
            src.contains("LIVE_SERVER_CONNECTION_WARNING =") &&
                src.contains("Sem conexão com o servidor"),
        )
    }

    @Test
    fun item7_toqueDuploEmPararNaoReabreACapturaDuranteAConclusao() {
        val src = activitySource()
        val click = bodyOf(src, "buttonLiveMicStop?.setOnClickListener {", "buttonLiveLanguage.setOnClickListener")
        val guardAt = click.indexOf("if (liveFinalizing)")
        val stopAt = click.indexOf("liveTranscribing")
        assertTrue("INT-36 §2.7: o toque duplo em Parar é guardado antes de qualquer novo início", guardAt >= 0 && guardAt < stopAt)
        assertTrue(click.contains("Ainda concluindo a transcrição ao vivo"),)
    }
}
