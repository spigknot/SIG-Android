package br.gov.sp.pcsp.launcher.livestream

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * INT-38 — veredito do detector de fala por bloco:
 * [SPEECH] (fala), [NO_SPEECH] (sem fala) e [DOUBT] (porta ausente, `Failure`,
 * exceção, interrupção ou prazo esgotado). Só [SPEECH] marca o trecho; a
 * dúvida nunca é convertida em fala nem em "sem fala".
 */
enum class LiveServerSpeechVerdict { SPEECH, NO_SPEECH, DOUBT }

/**
 * INT-37/INT-38 — executa a porta de fala por bloco ([PreviewBlockSpeechGate],
 * a mesma do ao vivo local: Silero CPU, modo 1, nível 1) **somente depois** de
 * o servidor devolver uma resposta vazia ao definitivo.
 *
 * A checagem é assíncrona: [submit] devolve imediatamente para o executor de
 * upload poder enviar o próximo trecho, e o resultado chega por callback até o
 * prazo de quem chamou (a Activity usa 4 s). O trabalho roda num pool fixo de
 * [WORKERS] threads daemon; não há uma thread nova por checagem. Prazo
 * esgotado completa o resultado como [LiveServerSpeechVerdict.DOUBT], mas a
 * porta física que já entrou no pool continua ocupando a própria vaga até
 * retornar — e o mesmo trecho não pode iniciar outra checagem nesse meio-tempo
 * ([inFlight]). Se o pool estiver lotado, o chamador recebe `false` e trata
 * como dúvida, sem criar thread nem fila de tarefas.
 *
 * Este probe nunca decide envio nem descarta áudio: o definitivo já foi
 * enviado antes de ele ser chamado.
 */
object LiveServerSpeechProbe {

    private const val WORKERS = 2

    /** Chaves de trechos com uma chamada física em andamento (inclusive após o prazo). */
    private val inFlight = ConcurrentHashMap.newKeySet<Any>()

    private val workerSeq = AtomicInteger(0)

    private val workers: ThreadPoolExecutor = ThreadPoolExecutor(
        WORKERS,
        WORKERS,
        0L,
        TimeUnit.MILLISECONDS,
        SynchronousQueue(),
        ThreadFactory { runnable ->
            Thread(runnable, "live-server-vad-${workerSeq.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )

    private val timeouts: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "live-server-vad-timeout").apply { isDaemon = true }
    }

    /** Traduz o outcome da porta; `Failure`/ausência/nulo são sempre dúvida. */
    fun verdictOf(outcome: PreviewBlockGateOutcome?): LiveServerSpeechVerdict = when (outcome) {
        PreviewBlockGateOutcome.NoSpeech -> LiveServerSpeechVerdict.NO_SPEECH
        PreviewBlockGateOutcome.Speech -> LiveServerSpeechVerdict.SPEECH
        is PreviewBlockGateOutcome.Failure, null -> LiveServerSpeechVerdict.DOUBT
    }

    /**
     * Agenda uma checagem e devolve `true` se ela entrou no pool. `false` =
     * não iniciou: o mesmo [key] já tem uma checagem física rodando (mesmo que
     * já tenha estourado o prazo) ou as [WORKERS] vagas estão ocupadas. Quem
     * chamou deve tratar `false` como [LiveServerSpeechVerdict.DOUBT].
     *
     * [onResult] é chamado uma única vez, com o veredito e o tempo de parede
     * em milissegundos desde a submissão até a decisão (inclusive quando é o
     * timeout). Pode rodar na thread do worker ou na thread do timeout; nunca
     * na thread principal por conta deste objeto.
     */
    fun submit(
        key: Any,
        gate: PreviewBlockSpeechGate?,
        pcm16le: ByteArray,
        wsSample: Long,
        weSample: Long,
        timeoutMs: Long,
        onResult: (LiveServerSpeechVerdict, Long) -> Unit,
    ): Boolean {
        if (!inFlight.add(key)) return false
        val startedAt = System.nanoTime()
        val answer = CompletableFuture<LiveServerSpeechVerdict>()
        val timeoutTask = timeouts.schedule(
            { answer.complete(LiveServerSpeechVerdict.DOUBT) },
            timeoutMs.coerceAtLeast(1L),
            TimeUnit.MILLISECONDS,
        )
        try {
            workers.execute {
                val verdict = try {
                    if (gate == null) LiveServerSpeechVerdict.DOUBT
                    else verdictOf(gate.evaluate(pcm16le, wsSample, weSample).outcome)
                } catch (_: Throwable) {
                    LiveServerSpeechVerdict.DOUBT
                }
                try {
                    answer.complete(verdict)
                } finally {
                    timeoutTask.cancel(false)
                    inFlight.remove(key)
                }
            }
        } catch (_: RejectedExecutionException) {
            timeoutTask.cancel(false)
            inFlight.remove(key)
            return false
        }
        answer.whenComplete { verdict, _ ->
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            try {
                onResult(verdict ?: LiveServerSpeechVerdict.DOUBT, elapsedMs)
            } catch (_: Throwable) {
                // O callback da Activity já protege a sessão; nada aqui pode
                // derrubar a thread do pool nem o agendador de timeout.
            }
        }
        return true
    }
}
