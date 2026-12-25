package br.gov.sp.pcsp.launcher

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Executor A×M do lote (§8.1.2-§8.1.4) com adaptadores injetaveis.
 *
 * Serial (`Um por vez`): uma coluna por vez, sessao local reusada por coluna.
 * Paralelo: no maximo dois workers de modelo e exclusao mutua entre todos os
 * locais (nunca dois motores pesados juntos). Falha de abertura marca as
 * celulas da coluna e segue; falha de celula nao interrompe as demais.
 * Cancelamento interrompe novas submissoes e nao marca a fila como falha.
 */
class SttBatchRunner(
    private val columnFactory: ColumnFactory,
    private val serial: Boolean,
    private val onRow: (Int, String) -> Unit = { _, _ -> },
    private val onCell: (
        inputIndex: Int,
        model: SttBatchPlan.BatchModel,
        result: SttBatchPlan.CellResult
    ) -> Unit = { _, _, _ -> }
) {
    /** Cache de preparo por execução. A chave identifica entrada e parâmetros congelados. */
    class Preparation<K, V> {
        private val entries = java.util.concurrent.ConcurrentHashMap<K, java.util.concurrent.FutureTask<V>>()

        fun get(key: K, cancel: () -> Boolean, prepare: () -> V): V {
            if (cancel()) throw java.util.concurrent.CancellationException()
            val candidate = java.util.concurrent.FutureTask {
                if (cancel()) throw java.util.concurrent.CancellationException()
                prepare()
            }
            val previous = entries.putIfAbsent(key, candidate)
            if (previous == null) candidate.run()
            try {
                return (previous ?: candidate).get()
            } catch (error: java.util.concurrent.ExecutionException) {
                throw error.cause ?: error
            }
        }
    }

    /** Sessao de uma coluna (motor local reutilizado ou transporte remoto). */
    interface ColumnSession {
        fun transcribe(inputIndex: Int, cancel: () -> Boolean): SttBatchPlan.CellResult
        fun close()
    }

    /** Abre a sessao de uma coluna; excecao marca a coluna inteira. */
    fun interface ColumnFactory {
        fun open(model: SttBatchPlan.BatchModel): ColumnSession
    }

    fun run(
        runId: String,
        inputs: List<String>,
        models: List<SttBatchPlan.BatchModel>,
        cancel: () -> Boolean
    ): SttBatchPlan.BatchResults {
        val results = SttBatchPlan.BatchResults(runId, inputs, models)
        if (models.isEmpty() || inputs.isEmpty()) return results
        if (serial) {
            for (model in models) {
                if (cancel()) break
                runColumn(model, inputs, results, cancel)
            }
            return results
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = models.map { model ->
                executor.submit<Unit> {
                    if (!cancel()) runColumn(model, inputs, results, cancel)
                }
            }
            futures.forEach { it.get(10, TimeUnit.HOURS) }
        } finally {
            executor.shutdownNow()
        }
        return results
    }

    private fun runColumn(
        model: SttBatchPlan.BatchModel,
        inputs: List<String>,
        results: SttBatchPlan.BatchResults,
        cancel: () -> Boolean
    ) {
        if (!model.isLocal) return executeColumn(model, inputs, results, cancel)
        val reservation = try {
            LocalAsrOperations.reserve(cancel)
        } catch (_: java.util.concurrent.CancellationException) {
            return
        }
        reservation.use { executeColumn(model, inputs, results, cancel) }
    }

    private fun executeColumn(
        model: SttBatchPlan.BatchModel,
        inputs: List<String>,
        results: SttBatchPlan.BatchResults,
        cancel: () -> Boolean
    ) {
        if (cancel()) return
        val session = try {
            columnFactory.open(model)
        } catch (error: Exception) {
            val failure = SttBatchPlan.CellResult.Failure(
                error.message ?: error.javaClass.simpleName
            )
            inputs.indices.forEach { index ->
                if (!cancel()) record(results, index, model, failure)
            }
            return
        }
        try {
            for (index in inputs.indices) {
                if (cancel()) break
                val result = runCatching { session.transcribe(index, cancel) }.getOrElse { error ->
                    SttBatchPlan.CellResult.Failure(error.message ?: error.javaClass.simpleName)
                }
                if (result !is SttBatchPlan.CellResult.Pending &&
                    (!cancel() || result is SttBatchPlan.CellResult.Success)) record(results, index, model, result)
            }
        } finally {
            runCatching { session.close() }
        }
    }

    /**
     * INT-3A §3.3 — refaz SÓ as células selecionadas (modelo → índices de
     * entrada) sobre o mesmo [SttBatchPlan.BatchResults], preservando todas as
     * demais (inclusive de modelos remotos, que nem são abertos). Usado pelo
     * "Refazer na CPU" do lote.
     */
    fun runSelected(
        results: SttBatchPlan.BatchResults,
        models: List<SttBatchPlan.BatchModel>,
        selected: Map<String, Set<Int>>,
        cancel: () -> Boolean
    ): SttBatchPlan.BatchResults {
        if (models.isEmpty() || selected.isEmpty()) return results
        val runModel: (SttBatchPlan.BatchModel) -> Unit = { model ->
            val indices = selected[model.modelId]?.sorted().orEmpty()
            if (indices.isNotEmpty() && !cancel()) {
                if (model.isLocal) {
                    val reservation = try {
                        LocalAsrOperations.reserve(cancel)
                    } catch (_: java.util.concurrent.CancellationException) {
                        null
                    }
                    if (reservation != null) {
                        reservation.use { executeColumnSelected(model, indices, results, cancel) }
                    }
                } else {
                    executeColumnSelected(model, indices, results, cancel)
                }
            }
        }
        if (serial) {
            for (model in models) runModel(model)
            return results
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = models.map { model -> executor.submit<Unit> { runModel(model) } }
            futures.forEach { it.get(10, TimeUnit.HOURS) }
        } finally {
            executor.shutdownNow()
        }
        return results
    }

    private fun executeColumnSelected(
        model: SttBatchPlan.BatchModel,
        indices: List<Int>,
        results: SttBatchPlan.BatchResults,
        cancel: () -> Boolean
    ) {
        if (cancel()) return
        val session = try {
            columnFactory.open(model)
        } catch (error: Exception) {
            val failure = SttBatchPlan.CellResult.Failure(
                error.message ?: error.javaClass.simpleName
            )
            indices.forEach { index ->
                if (!cancel()) record(results, index, model, failure)
            }
            return
        }
        try {
            for (index in indices) {
                if (cancel()) break
                val result = runCatching { session.transcribe(index, cancel) }.getOrElse { error ->
                    SttBatchPlan.CellResult.Failure(error.message ?: error.javaClass.simpleName)
                }
                if (result !is SttBatchPlan.CellResult.Pending &&
                    (!cancel() || result is SttBatchPlan.CellResult.Success)
                ) record(results, index, model, result)
            }
        } finally {
            runCatching { session.close() }
        }
    }

    private fun record(
        results: SttBatchPlan.BatchResults,
        inputIndex: Int,
        model: SttBatchPlan.BatchModel,
        result: SttBatchPlan.CellResult
    ) {
        synchronized(results) {
            results.record(inputIndex, model.modelId, result)
            onRow(inputIndex, results.rowLabel(inputIndex))
        }
        onCell(inputIndex, model, result)
    }

    companion object {
        /** ZIP somente com um unico modelo remoto (condicoes legadas). */
        fun zipAllowed(models: List<SttBatchPlan.BatchModel>): Boolean =
            models.size == 1 && !models.single().isLocal
    }
}
