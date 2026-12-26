package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-6A §3 — proteção com a tela apagada.
 *
 * Contrato de encanamento dos fluxos novos do Whisper (arquivo/lote na
 * Transcrição e ao vivo na Ocorrência) com o `WhisperJobService`: admissão e
 * término em par em todo desfecho, notificação que cancela de verdade e
 * recusa que não deixa serviço/notificação órfãos. A regra de decisão mora em
 * `WhisperJobWiring` (testes próprios); aqui fica o fio de produção.
 */
class Int6AProtecaoTest {

    private val mainSrc: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun activitySource(): String =
        File(mainSrc, "java/br/gov/sp/pcsp/launcher/RemoteSttActivity.kt").readText()
            .lines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")

    private fun section(source: String, from: String, to: String): String {
        val start = source.indexOf(from)
        assertTrue("marcador ausente: $from", start >= 0)
        val end = source.indexOf(to, start + from.length)
        assertTrue("marcador final ausente: $to (depois de $from)", end > start)
        return source.substring(start, end)
    }

    @Test
    fun s3_aoVivoAdmiteOJOBEAceitaSoDepoisDaAdmissao() {
        val src = activitySource()
        val live = section(src, "private fun startLocalLiveMicTranscription(", "private fun openWhisperLiveSession(")
        assertTrue("o ao vivo do Whisper tem de pedir o job antes de carregar/gravar",
            live.contains("if (!iniciarJobVivoWhisper("))
        assertTrue("admissão recusada tem de parar o fluxo (sem serviço novo)",
            live.contains("Já há outro trabalho de transcrição em andamento"))

        assertTrue("o job do ao vivo é admitido pelo WhisperJobService",
            src.contains("val admissao = WhisperJobService.startJobOutcome("))
        assertTrue("o job do ao vivo é do tipo live",
            src.contains("WhisperJobLifecycle.KIND_LIVE"))
        assertTrue("admissão recusada não pode registrar encaminhador/ativo",
            src.contains("if (admissao == WhisperJobService.StartOutcome.ADMISSAO_RECUSADA) return false"))
        assertTrue("o work loader/sessão precisa ser visto como worker iniciado",
            src.contains("WhisperJobService.markWorkerStarted(applicationContext, token)"))
        assertTrue("o cancelar da notificação precisa de encaminhador registrado",
            src.contains("WhisperJobService.registerCancelForwarder(forwarder)"))
    }

    @Test
    fun s3_aoVivoTerminaEmTodoDesfechoIncluindoErroAoAbrirEGeracaoCancelada() {
        val src = activitySource()
        val open = section(src, "private fun openWhisperLiveSession(", "/** Entrada interna do APK isolado")
        var at = open.indexOf("showWhisperOpenError(")
        var achados = 0
        while (at >= 0) {
            achados += 1
            val janela = open.substring(at, minOf(open.length, at + 600))
            assertTrue("erro ao abrir sem terminar o job (janela $achados): $janela",
                janela.contains("terminarJobVivoWhisper(\"ERROR\")"))
            at = open.indexOf("showWhisperOpenError(", at + 1)
        }
        assertTrue("havia dois erros de abertura (rota nula e abertura recusada)", achados >= 2)
        val canceladas = Regex("terminarJobVivoWhisper\\(\"CANCELLED\"\\)").findAll(open).count()
        assertTrue("abertura/geração cancelada tem de terminar o job CANCELLED", canceladas >= 2)

        assertTrue("o resultado final do ao vivo tem de terminar o job pelo desfecho",
            src.contains("terminarJobVivoWhisper(WhisperJobWiring.liveTerminal(localLiveDefinitive, outcome))"))
    }

    @Test
    fun s3_loteDeArquivoAdmiteNoInicioETerminaNoFinally() {
        val src = activitySource()
        val lote = section(src, "private fun runBatchTranscription(", "private fun openOffline(")
        assertTrue("o lote de arquivo tem de admitir o job",
            lote.contains("WhisperJobService.startJobOutcome("))
        assertTrue("o lote é um job de arquivo",
            lote.contains("WhisperJobLifecycle.KIND_FILE"))
        assertTrue("o lote precisa registrar o encaminhador de cancelamento",
            lote.contains("WhisperJobService.registerCancelForwarder(cancelForwarder)"))
        val recusa = lote.indexOf("if (jobAdmissao == WhisperJobService.StartOutcome.ADMISSAO_RECUSADA)")
        val registro = lote.indexOf("WhisperJobService.registerCancelForwarder(cancelForwarder)")
        assertTrue("admissão recusada tem de parar antes de registrar encaminhador",
            recusa >= 0 && registro > recusa)
        assertTrue("admissão recusada tem de devolver o processamento",
            lote.substring(recusa, minOf(lote.length, recusa + 400)).contains("return"))

        assertTrue("o worker do lote marca início real",
            lote.contains("WhisperJobService.markWorkerStarted(applicationContext, jobToken)"))
        assertTrue("o terminal do lote sai pelo desfecho no finally",
            lote.contains("finally {") &&
                lote.contains("WhisperJobService.unregisterCancelForwarder(cancelForwarder)") &&
                lote.contains("WhisperJobService.finishJob(jobToken, jobTerminal)"))
        assertTrue("o lote calcula o terminal pelo desfecho",
            lote.contains("WhisperJobWiring.batchTerminal("))
    }

    @Test
    fun s3_cancelarDaNotificacaoChegaAoTrabalho() {
        val src = activitySource()
        assertTrue("o cancelamento do ao vivo encaminha pela regra de cancelamento",
            src.contains("WhisperJobWiring.liveCancel("))
        assertTrue("o encaminhador do ao vivo chama o stop real",
            src.contains("stopLiveMicTranscription(generateDefinitive = false)"))
        assertTrue("o cancelamento do lote encaminha pela regra de cancelamento",
            src.contains("WhisperJobWiring.batchCancel("))
        assertTrue("o encaminhador do lote marca o cancelamento real",
            src.contains("cancelRequested = true"))
        assertFalse("o forwarder do ao vivo não pode ser um no-op que só devolve true",
            src.contains("val forwarder: (Long) -> Boolean = { gen ->\n            true\n        }"))
    }
}
