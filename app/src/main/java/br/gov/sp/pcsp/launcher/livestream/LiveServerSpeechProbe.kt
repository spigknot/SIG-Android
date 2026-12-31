package br.gov.sp.pcsp.launcher.livestream

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * INT-37 — executa a porta de fala por bloco ([PreviewBlockSpeechGate], a
 * mesma do ao vivo local: Silero CPU, modo 1, nível 1) **somente depois** de o
 * servidor devolver uma resposta vazia ao definitivo.
 *
 * A porta roda numa thread própria e o chamador espera no máximo [timeoutMs]
 * (quem chama é o executor de upload da Activity, nunca a thread principal).
 * Só `PreviewBlockGateOutcome.NoSpeech` explícito devolve `true` — "pode
 * confirmar o trecho vazio, sem aviso". Porta ausente, `Failure`, exceção,
 * interrupção ou prazo esgotado devolvem `false`: na dúvida o trecho conta como
 * fala e mantém a regra da INT-36 (mais uma tentativa e aviso de que o servidor
 * não devolveu texto). Este probe nunca decide envio nem descarta áudio: o
 * definitivo já foi enviado antes de ele ser chamado.
 */
object LiveServerSpeechProbe {

    fun saysNoSpeech(
        gate: PreviewBlockSpeechGate?,
        pcm16le: ByteArray,
        wsSample: Long,
        weSample: Long,
        timeoutMs: Long,
    ): Boolean {
        if (gate == null) return false
        val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "live-server-vad").apply { isDaemon = true }
        }
        try {
            val future = worker.submit<PreviewBlockGateOutcome> {
                gate.evaluate(pcm16le, wsSample, weSample).outcome
            }
            return try {
                future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS) === PreviewBlockGateOutcome.NoSpeech
            } catch (_: TimeoutException) {
                future.cancel(true)
                false
            } catch (_: InterruptedException) {
                future.cancel(true)
                Thread.currentThread().interrupt()
                false
            } catch (_: Throwable) {
                future.cancel(true)
                false
            }
        } finally {
            worker.shutdownNow()
        }
    }
}
