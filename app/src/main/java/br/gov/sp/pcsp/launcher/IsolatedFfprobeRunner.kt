package br.gov.sp.pcsp.launcher

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.FFprobeSession
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Executa cada sessao do FFprobe em uma thread dedicada de uso unico.
 *
 * No FFmpegKit 6.0 (`fftools_ffprobe.c`), a variavel thread-local `output_filename`
 * (usada por `-o`) nao e limpa em `ffprobe_var_cleanup()`. No pool padrao de 10
 * threads do `FFprobeKit.executeWithArgumentsAsync`, a partir da 11a execucao com
 * `-o` no mesmo processo a thread reaproveitada falha imediatamente com
 * `provided as output filename, but ... was already specified`, e chamadas sem `-o`
 * na mesma thread redirecionam a saida para o ponteiro residual.
 *
 * Usar um `ExecutorService` de thread unica encerrado em `finally` garante TLS
 * nativo zerado em toda sondagem e liberacao imediata da thread ao concluir.
 */
internal object IsolatedFfprobeRunner {

    internal const val DEFAULT_TIMEOUT_MS = 120_000L
    private const val POLL_INTERVAL_MS = 200L
    private const val CANCEL_GRACE_MS = 2_000L

    private val threadCounter = AtomicLong(0L)

    fun execute(
        arguments: Array<String>,
        onSessionStarted: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        onSessionFinished: (Long) -> Unit = {},
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): FFprobeSession = runIsolated(
        arguments = arguments,
        executorFactory = ::newSingleUseExecutor,
        launch = { args, onComplete, executor ->
            FFprobeKit.executeWithArgumentsAsync(args, { onComplete() }, executor)
        },
        sessionIdOf = { it.sessionId },
        cancelSession = { FFmpegKit.cancel(it) },
        onSessionStarted = onSessionStarted,
        isCancelled = isCancelled,
        onSessionFinished = onSessionFinished,
        timeoutMs = timeoutMs
    )

    internal fun <S> runIsolated(
        arguments: Array<String>,
        executorFactory: () -> ExecutorService,
        launch: (Array<String>, () -> Unit, ExecutorService) -> S,
        sessionIdOf: (S) -> Long,
        cancelSession: (Long) -> Unit,
        onSessionStarted: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        onSessionFinished: (Long) -> Unit = {},
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): S {
        val executor = executorFactory()
        val latch = CountDownLatch(1)
        var startedId: Long? = null
        var cancelRequested = false
        var completed = false
        try {
            val session = launch(arguments, { latch.countDown() }, executor)
            val id = sessionIdOf(session)
            startedId = id
            onSessionStarted(id)
            fun requestCancelOnce() {
                if (!cancelRequested) {
                    cancelRequested = true
                    cancelSession(id)
                }
            }
            val safeTimeoutMs = timeoutMs.coerceAtLeast(1L)
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(safeTimeoutMs)
            try {
                while (true) {
                    if (isCancelled()) {
                        requestCancelOnce()
                        completed = latch.await(CANCEL_GRACE_MS, TimeUnit.MILLISECONDS)
                        break
                    }
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) {
                        requestCancelOnce()
                        completed = latch.await(CANCEL_GRACE_MS, TimeUnit.MILLISECONDS)
                        break
                    }
                    val waitMs = minOf(POLL_INTERVAL_MS, TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1L))
                    if (latch.await(waitMs, TimeUnit.MILLISECONDS)) {
                        completed = true
                        break
                    }
                }
            } catch (interrupted: InterruptedException) {
                requestCancelOnce()
                Thread.currentThread().interrupt()
                throw interrupted
            }
            return session
        } finally {
            startedId?.let(onSessionFinished)
            if (completed) executor.shutdown() else executor.shutdownNow()
        }
    }

    fun failureSummary(session: FFprobeSession, maxLength: Int = 240): String =
        failureSummary(
            logs = runCatching { session.allLogsAsString }.getOrNull(),
            failStackTrace = runCatching { session.failStackTrace }.getOrNull(),
            maxLength = maxLength
        )

    fun failureSummary(logs: String?, failStackTrace: String?, maxLength: Int = 240): String {
        val safeLimit = maxLength.coerceAtLeast(1)
        val logLines = logs.orEmpty()
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val raw = if (logLines.isNotEmpty()) {
            logLines.takeLast(3).joinToString(" | ")
        } else {
            failStackTrace.orEmpty()
                .lines()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
        }
        return raw.take(safeLimit)
    }

    internal fun newSingleUseExecutor(): ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "sig-ffprobe-${threadCounter.incrementAndGet()}")
        }
}
