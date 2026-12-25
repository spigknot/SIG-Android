package br.gov.sp.pcsp.launcher

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Operacoes do ASR local em escopo de aplicacao (§4.5).
 *
 * Um unico job por chave (registro atomico antes de despachar), sem reter
 * Activity: a tela fecha e reabre reconectando ao estado/progresso vigente.
 * Fechar a tela nunca cancela; cancelamento e explicito e nunca cancela a
 * promocao de uma instalacao em curso (quem promove e o proprio job).
 */
class LocalAsrOperations(
    private val executor: ExecutorService = Executors.newCachedThreadPool()
) {
    /** Permissão transferível: carga e fechamento do streaming ocorrem em threads diferentes. */
    class Lease internal constructor(private val gate: java.util.concurrent.Semaphore) : java.io.Closeable {
        private val closed = java.util.concurrent.atomic.AtomicBoolean()
        override fun close() {
            if (closed.compareAndSet(false, true)) gate.release()
        }
    }

    companion object {
        private val heavy = java.util.concurrent.Semaphore(1, true)
        private val ids = java.util.concurrent.atomic.AtomicLong()
        fun sessionKey(prefix: String) = "$prefix:${ids.incrementAndGet()}"

        fun reserve(cancel: () -> Boolean = { false }): Lease {
            while (!cancel()) {
                if (!heavy.tryAcquire(50, TimeUnit.MILLISECONDS)) continue
                val lease = Lease(heavy)
                if (!cancel()) return lease
                lease.close()
                break
            }
            throw java.util.concurrent.CancellationException()
        }

        /**
         * INT-4A §3.4 — reserva **sem espera** para quem precisa recusar a
         * remoção quando já existe transcrição em andamento em vez de enfileirar.
         */
        fun tryReserve(): Lease? =
            if (heavy.tryAcquire()) Lease(heavy) else null
    }

    /** Handle de um job em voo. */
    inner class JobHandle<T>(val key: String, internal val future: Future<T>) {
        internal val cancelRequested = java.util.concurrent.atomic.AtomicBoolean(false)
        val isDone: Boolean get() = future.isDone

        /** Aguarda o resultado no chamador (nunca na thread principal). */
        fun awaitResult(timeout: Long, unit: TimeUnit): T =
            future.get(timeout, unit)
    }

    data class Progress(val label: String, val percent: Int)
    private val transfers = ConcurrentHashMap<String, Progress>()
    private val benchmarkProgressMap = ConcurrentHashMap<String, LocalAsrBenchmark.Progress>()
    fun progress(key: String): Progress? = transfers[key]
    fun benchmarkProgress(key: String): LocalAsrBenchmark.Progress? = benchmarkProgressMap[key]

    /** INT-4A §3.3 — progresso e mensagem de trabalhos com vários pacotes (Whisper). */
    private val works = ConcurrentHashMap<String, Progress>()
    private val messages = ConcurrentHashMap<String, String>()
    private val technical = ConcurrentHashMap<String, String>()

    fun workProgress(key: String): Progress? = works[key]
    fun workMessage(key: String): String? = messages[key]

    /** INT-4B §2.7 — detalhe técnico da última falha, mostrado só em "Detalhes". */
    fun technicalDetail(key: String): String? = technical[key]

    fun publishTechnicalDetail(key: String, detail: String) {
        synchronized(listeners) {
            if (detail.isBlank()) technical.remove(key) else technical[key] = detail
            setState("work-detail:$key", detail)
        }
    }

    fun publishWork(key: String, label: String, percent: Int) {
        synchronized(listeners) {
            works[key] = Progress(label, percent.coerceIn(0, 100))
            setState("work:$key", label)
        }
    }

    fun publishWorkMessage(key: String, message: String) {
        synchronized(listeners) {
            if (message.isBlank()) messages.remove(key) else messages[key] = message
            setState("work-message:$key", message)
        }
    }

    /** Remove o progresso/mensagem de um job que terminou (estado terminal fica). */
    fun clearWork(key: String) {
        synchronized(listeners) {
            works.remove(key)
            messages.remove(key)
            technical.remove(key)
            states.remove("work:$key")
            states.remove("work-message:$key")
            states.remove("work-detail:$key")
        }
    }
    fun publishProgress(key: String, file: String, bytes: Long, size: Long, total: Long, expected: Long) {
        synchronized(listeners) {
            if (states[key] != "DOWNLOADING" || expected <= 0) return
            val label = DownloadSizeFormat.rotuloProgresso(file, total, expected)
            transfers[key] = Progress(label, (100.0 * total / expected).toInt().coerceIn(0, 100))
            setState("progress:$key", label)
        }
    }

    fun publishBenchmarkProgress(key: String, progress: LocalAsrBenchmark.Progress) {
        synchronized(listeners) {
            if (states[key] != "RUNNING") return
            benchmarkProgressMap[key] = progress
            setState("benchmark-progress:$key", "${progress.percent}%")
        }
    }

    // Reserva antes de despachar: um segundo clique não enfileira uma operação incompatível.
    @Synchronized
    fun <T> submitPackage(action: String, key: String, task: () -> T): JobHandle<T>? {
        val actions = listOf("download", "install", "delete")
        require(action in actions)
        if (actions.any { jobs.containsKey("$it:$key") }) return null
        return submitOnce("$action:$key", task)
    }

    private val jobs = ConcurrentHashMap<String, JobHandle<*>>()
    private val states = ConcurrentHashMap<String, String>()
    private val listeners = Collections.synchronizedList(mutableListOf<(String, String) -> Unit>())

    /**
     * Despacha [task] se nao houver job vivo com a mesma chave; caso
     * contrario devolve o handle existente (nunca um segundo worker).
     * O registro e atomico: quem perde a corrida nao despacha nada.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T> submitOnce(key: String, task: () -> T): JobHandle<T> {
        val future = java.util.concurrent.CompletableFuture<T>()
        val candidate = JobHandle(key, future)
        val existing = jobs.putIfAbsent(key, candidate)
        if (existing != null) return existing as JobHandle<T>
        // Registro atomico feito antes do despacho: perdedor nunca roda a task.
        java.util.concurrent.CompletableFuture
            .supplyAsync<T>({ task() }, executor)
            .whenComplete { value, error ->
                jobs.remove(key, candidate)
                if (error == null) future.complete(value) else future.completeExceptionally(error)
            }
        return candidate
    }

    /** Cancela o job da chave, se houver. Promocao em curso nao e cancelada. */
    fun cancel(key: String): Boolean {
        val handle = jobs[key] ?: return false
        return handle.cancelRequested.compareAndSet(false, true)
    }

    /** Aguarda o encerramento de um job especifico (nunca chamar na UI thread). */
    fun awaitJob(key: String, timeoutMs: Long = 5_000L) {
        val handle = jobs[key] ?: return
        runCatching { handle.awaitResult(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    /** Publica o estado observavel da chave para todos os observadores. */
    fun setState(key: String, value: String) {
        synchronized(listeners) {
            val previous = states.put(key, value)
            if (previous == "DOWNLOADING" && value != "DOWNLOADING") {
                transfers.remove(key)
                states.remove("progress:$key")
            }
            if (previous == "RUNNING" && value != "RUNNING") {
                benchmarkProgressMap.remove(key)
                states.remove("benchmark-progress:$key")
            }
            listeners.toList().forEach { listener ->
                runCatching { listener(key, value) }
            }
        }
    }

    fun stateOf(key: String): String? = states[key]
    fun cancelled(key: String): Boolean = jobs[key]?.cancelRequested?.get() == true
    private val results = ConcurrentHashMap<String, Any>()

    fun publishResult(key: String, result: Any) {
        results[key] = result
        setState(key, "READY")
    }

    fun takeResult(key: String): Any? = results.remove(key)?.also { states.remove(key, "READY") }

    /** Registra observador e repete imediatamente o estado vigente (reconexao). */
    fun addListener(listener: (String, String) -> Unit) {
        synchronized(listeners) {
            listeners += listener
            states.forEach { (key, value) -> runCatching { listener(key, value) } }
        }
    }

    fun removeListener(listener: (String, String) -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
