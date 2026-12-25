package br.gov.sp.pcsp.launcher

/** Plano/matriz do lote A×M (§8): resultados indexados por entrada e modelo.
 *
 * A chave logica e `(runId, indiceOriginal, modelId)` — nunca basename,
 * rotulo ou ordem de conclusao. Ordem de linhas = entrada; colunas = ordem
 * do catalogo filtrado, congeladas antes da primeira requisicao.
 */
object SttBatchPlan {
    /** Motivo exato de erro generico (mesmo texto do Windows). */
    const val REASON_ERROR = "Erro na transcrição/conversão"
    const val REASON_EMPTY = "Transcrição vazia"
    const val REASON_ECHO = "Servidor retornou o nome do arquivo enviado"

    /** Modelo de uma coluna da matriz. */
    data class BatchModel(
        val routeId: String,
        val modelId: String,
        val title: String,
        val isLocal: Boolean,
        val backend: String = ""
    )

    /** Resultado de uma celula. */
    sealed interface CellResult {
        /**
         * INT-3 §3.2 — `partial`/`note` são a marca de resultado parcial (texto
         * com fala faltando). Parcial NUNCA vira completo no relatório.
         */
        data class Success(
            val text: String,
            val bytesSent: Long = 0L,
            val sentName: String? = null,
            val partial: Boolean = false,
            val note: String = "",
            /** INT-3A §3.5 — origem do parcial (ex.: "npu") para a oferta de refazer. */
            val phase: String = "",
        ) : CellResult
        data class Failure(
            val detail: String,
            /** INT-3A §3.4 — fase de origem; só "npu" habilita a oferta de CPU. */
            val phase: String = "",
        ) : CellResult
        data object Pending : CellResult
    }

    /**
     * INT-3A §3.3 — seleção das células que podem ser refeitas na CPU no lote:
     * só células do Whisper com falha/parcial de origem NPU (`phase == "npu"`).
     * Nada de modelos remotos ou de células já completas.
     */
    object SttBatchRetry {
        fun npuCells(
            results: BatchResults,
            models: List<BatchModel>,
        ): Map<String, Set<Int>> {
            val out = LinkedHashMap<String, MutableSet<Int>>()
            for (model in models) {
                if (!model.isLocal) continue
                for (index in results.inputs.indices) {
                    val phase = when (val cell = results.cell(index, model.modelId)) {
                        is CellResult.Failure -> cell.phase
                        is CellResult.Success -> if (cell.partial) cell.phase else ""
                        else -> ""
                    }
                    if (phase == "npu") {
                        out.getOrPut(model.modelId) { linkedSetOf() }.add(index)
                    }
                }
            }
            return out
        }
    }

    /** Celula no formato do relatorio Windows: texto + erro por modelo. */
    data class HtmlCell(
        val text: String = "",
        val error: String = "",
        val pending: Boolean = false,
        val partial: Boolean = false,
        val note: String = "",
    )

    /** Linha do relatorio: nome original, nome enviado e uma celula por modelo. */
    data class HtmlJob(
        val originalName: String,
        val sentName: String? = null,
        val cells: List<HtmlCell>,
        val sentNamesByColumn: List<String?> = emptyList()
    ) {
        /** Material desta execucao: alguma celula terminal com texto ou erro. */
        fun hasMaterial(resultsRow: List<CellResult>): Boolean =
            resultsRow.any { it !is CellResult.Pending }
    }

    /** Motivo do problema de uma celula (regras de `domain_models.py`). */
    fun problemReason(cell: HtmlCell, sentName: String?): String {
        val clean = cell.text.trim()
        if (cell.partial) return ""
        if (cell.error.isNotBlank()) return REASON_ERROR
        if (clean.isEmpty()) return REASON_EMPTY
        if (!sentName.isNullOrBlank()) {
            val firstLine = clean.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (clean == sentName || firstLine == sentName) return REASON_ECHO
        }
        return ""
    }

    /** Marca textual de parcial usada nos relatórios TXT/HTML. */
    fun partialMarker(note: String): String =
        "[PARCIAL: ${note.trim().ifBlank { "texto incompleto" }}]"

    fun cellResultToHtml(result: CellResult): HtmlCell = when (result) {
        is CellResult.Success -> HtmlCell(
            text = result.text,
            partial = result.partial,
            note = result.note,
        )
        is CellResult.Failure -> HtmlCell(error = result.detail)
        CellResult.Pending -> HtmlCell(pending = true)
    }

    /** Status consolidado de uma linha (todas as colunas). */
    enum class RowStatus { COMPLETE, PARTIAL, ERROR, EMPTY, PENDING }

    /** Coletor thread-safe dos resultados A×M de uma execucao. */
    class BatchResults(
        val runId: String,
        val inputs: List<String>,
        val models: List<BatchModel>
    ) {
        private val lock = Any()
        private val cells: MutableMap<Pair<Int, String>, CellResult> = mutableMapOf()

        fun record(inputIndex: Int, modelId: String, result: CellResult) {
            synchronized(lock) { cells[inputIndex to modelId] = result }
        }

        fun cell(inputIndex: Int, modelId: String): CellResult =
            synchronized(lock) { cells[inputIndex to modelId] ?: CellResult.Pending }

        fun row(inputIndex: Int): List<CellResult> = models.map { cell(inputIndex, it.modelId) }

        private fun isValid(result: CellResult): Boolean = result is CellResult.Success &&
            (result.partial || problemReason(cellResultToHtml(result), result.sentName).isEmpty())

        fun validCell(inputIndex: Int, modelId: String): CellResult.Success? =
            (cell(inputIndex, modelId) as? CellResult.Success)?.takeIf(::isValid)

        fun singleText(): String? = if (inputs.size == 1 && models.size == 1) {
            validCell(0, models.single().modelId)?.text
        } else null

        /** Quantos resultados parciais existem no lote (para a tela/relatório). */
        fun partialCount(): Int =
            synchronized(lock) { cells.values.count { it is CellResult.Success && it.partial } }

        /** Motivos/intervalos dos parciais, na ordem de registro (sem texto). */
        fun partialNotes(): List<String> =
            synchronized(lock) {
                cells.values.filterIsInstance<CellResult.Success>()
                    .filter { it.partial }
                    .map { it.note.trim().ifBlank { "resultado parcial" } }
            }

        /** Uma passagem pela matriz alimenta o consolidado e os TXT individuais. */
        fun exportText(directory: java.io.File): String = buildString {
            for (index in inputs.indices) {
                var header = false
                for (model in models) {
                    val cell = validCell(index, model.modelId) ?: continue
                    val base = TranscriptionReport.safeBaseName(inputs[index])
                    val target = TranscriptionReport.uniqueFile(directory, "${base}__${model.routeId.replace('/', '_')}.txt")
                    val text = cell.text.trim()
                    val marker = if (cell.partial) partialMarker(cell.note) else ""
                    target.writeText(
                        if (marker.isEmpty()) "$text\n" else "$text\n$marker\n",
                        Charsets.UTF_8,
                    )
                    if (!header) append("Arquivo: ${inputs[index]}\n")
                    header = true
                    append(if (marker.isEmpty()) "${model.title}:\n$text\n\n"
                    else "${model.title} (${partialMarker(cell.note)}):\n$text\n\n")
                }
            }
        }

        fun rowStatus(inputIndex: Int): RowStatus {
            val row = row(inputIndex)
            val successes = row.count(::isValid)
            val hasPartial = row.any { it is CellResult.Success && it.partial }
            return when {
                row.isEmpty() -> RowStatus.EMPTY
                successes == row.size && !hasPartial -> RowStatus.COMPLETE
                successes > 0 -> RowStatus.PARTIAL
                row.any { it is CellResult.Pending } -> RowStatus.PENDING
                row.any { it is CellResult.Failure || it is CellResult.Success && it.text.isNotBlank() } -> RowStatus.ERROR
                else -> RowStatus.EMPTY
            }
        }

        fun rowLabel(inputIndex: Int): String {
            val row = row(inputIndex)
            val done = row.count { it !is CellResult.Pending }
            val successes = row.count(::isValid)
            val hasPartial = row.any { it is CellResult.Success && it.partial }
            return when {
                models.isEmpty() -> "Erro"
                successes == models.size && !hasPartial -> "OK"
                successes > 0 && done == models.size -> "Parcial $successes/${models.size}"
                successes > 0 && hasPartial -> "Parcial $successes/${models.size}"
                done == models.size && models.isNotEmpty() -> "Erro"
                done > 0 -> "Transcrevendo $done/${models.size}"
                else -> "Aguardando"
            }
        }

        fun validRowCount(): Int = inputs.indices.count { rowStatus(it) == RowStatus.COMPLETE ||
            rowStatus(it) == RowStatus.PARTIAL }

        fun problemCellCount(): Int =
            inputs.indices.sumOf { i -> row(i).count { it !is CellResult.Pending && !isValid(it) } }

        fun totalSentBytes(): Long =
            synchronized(lock) {
                cells.values.filterIsInstance<CellResult.Success>().sumOf { it.bytesSent }
            }

        fun hasMaterial(inputIndex: Int): Boolean =
            row(inputIndex).any { it !is CellResult.Pending }

        fun toHtmlJobs(sentNames: List<String?> = emptyList()): List<HtmlJob> =
            inputs.indices.filter { hasMaterial(it) }.map { index ->
                val cells = row(index)
                HtmlJob(
                    originalName = inputs[index],
                    sentName = cells.filterIsInstance<CellResult.Success>().firstNotNullOfOrNull { it.sentName }
                        ?: sentNames.getOrNull(index),
                    cells = cells.map { cellResultToHtml(it) },
                    sentNamesByColumn = cells.map { cell ->
                        (cell as? CellResult.Success)?.sentName ?: sentNames.getOrNull(index)
                    }
                )
            }
    }
}
