package br.gov.sp.pcsp.launcher

import java.util.Locale

/** HTML do lote identico ao Windows (`reporting.py`), sem PDF (§8.2).
 *
 * Porte literal de `html_document`/`write_html_report`: mesmo template, CSS,
 * colgroup com `table-layout: fixed`, `pre-wrap`, escape `quote=True`
 * (`'` -> `&#x27;`) e motivos de `domain_models.py`. Uma linha valida quando
 * ao menos uma celula e valida; celula invalida em lote misto vira
 * `<em>Falhou</em>` e tambem entra no relatorio de problemas.
 */
object SttBatchHtml {

    /** Estatisticas formatadas pelo chamador (mesmos rotulos do Windows). */
    data class BatchStatsInput(
        val method: String,
        val fileCount: Int,
        val modeLabel: String,
        val serverLabel: String,
        val modelLabels: List<String> = emptyList(),
        val multiModel: Boolean = false,
        val zipLevel: String? = null,
        val parallelRequests: Int? = null,
        val totalSentBytes: Long = 0L,
        val vadSpeechText: String? = null,
        val vadInputText: String? = null,
        val vadOutputText: String? = null,
        val vadReductionText: String? = null,
        val vadProcessingText: String? = null,
        val validCount: Int = 0,
        val problemCount: Int = 0,
        val elapsedText: String = ""
    )

    /** Lista ordenada de estatisticas como `_batch_report_stats` (adaptada). */
    fun buildStats(input: BatchStatsInput): List<Pair<String, String>> {
        val stats = mutableListOf(
            "Método" to input.method,
            "Arquivos" to input.fileCount.toString(),
            "Modo" to input.modeLabel,
            "Servidor" to input.serverLabel
        )
        if (input.multiModel) {
            input.modelLabels.forEachIndexed { index, label ->
                stats += ("Modelo ${index + 1}" to label)
            }
        }
        if (input.zipLevel != null) {
            stats += "Nível ZIP" to input.zipLevel
        } else {
            stats += "Requisições paralelas" to (input.parallelRequests ?: 1).toString()
            stats += "Total enviado" to DownloadSizeFormat.legivel(input.totalSentBytes)
        }
        if (input.vadSpeechText != null) {
            stats += "VAD — voz detectada" to input.vadSpeechText
            stats += "VAD — entrada" to (input.vadInputText ?: "")
            stats += "VAD — saída" to (input.vadOutputText ?: "")
            stats += "VAD — redução" to (input.vadReductionText ?: "")
            stats += "VAD — processamento" to (input.vadProcessingText ?: "")
        }
        stats += "Na tabela" to input.validCount.toString()
        stats += "Com problemas" to input.problemCount.toString()
        stats += "Tempo" to input.elapsedText
        return stats
    }

    /** Gera (principal, problemas) para os jobs e nomes de modelo congelados. */
    fun buildDocuments(
        jobs: List<SttBatchPlan.HtmlJob>,
        modelNames: List<String>,
        stats: List<Pair<String, String>>? = null
    ): Pair<String, String> {
        // Como o Windows: sem jobs as colunas derivadas somem (modo simples);
        // com jobs, valem os nomes congelados do plano.
        val effectiveNames = if (jobs.isEmpty()) emptyList() else modelNames
        val multiModel = effectiveNames.size > 1
        val validRows = mutableListOf<String>()
        val problemRows = mutableListOf<String>()
        for (job in jobs) {
            val transcripts = (0 until effectiveNames.size).map { index ->
                job.cells.getOrElse(index) { SttBatchPlan.HtmlCell() }.text
            }
            val problems = transcripts.mapIndexed { index, transcript ->
                SttBatchPlan.problemReason(
                    job.cells.getOrElse(index) { SttBatchPlan.HtmlCell(text = transcript) },
                    job.sentNamesByColumn.getOrElse(index) { job.sentName }
                )
            }
            if (multiModel) {
                if (problems.any { it.isEmpty() }) {
                    val cells = mutableListOf("<td>${escape(job.originalName)}</td>")
                    transcripts.forEachIndexed { index, transcript ->
                        val cell = job.cells.getOrNull(index)
                        cells += when {
                            cell?.pending == true -> "<td><em>Não executado</em></td>"
                            !problems[index].isEmpty() -> "<td><em>Falhou</em></td>"
                            cell?.partial == true -> "<td>${escape(transcript)}<br><em>" +
                                escape(SttBatchPlan.partialMarker(cell.note)) + "</em></td>"
                            else -> "<td>${escape(transcript)}</td>"
                        }
                    }
                    validRows += "<tr>" + cells.joinToString("") + "</tr>"
                }
                problems.forEachIndexed { index, problem ->
                    if (problem.isEmpty() || job.cells.getOrNull(index)?.pending == true) return@forEachIndexed
                    val error = job.cells.getOrElse(index) { SttBatchPlan.HtmlCell() }.error
                    val detail = error.ifBlank { transcripts[index] }.ifBlank { "(sem retorno)" }
                    problemRows += "<tr>" +
                        "<td>${escape(job.originalName)}</td>" +
                        "<td>${escape(effectiveNames[index])}</td>" +
                        "<td>${escape(problem)}</td>" +
                        "<td>${escape(detail)}</td>" +
                        "</tr>"
                }
                continue
            }
            val transcript = transcripts.firstOrNull().orEmpty()
            val problem = problems.firstOrNull().orEmpty()
            if (problem.isNotEmpty()) {
                val cell = job.cells.firstOrNull() ?: SttBatchPlan.HtmlCell()
                val details = cell.error.ifBlank { transcript }.ifBlank { "(sem retorno)" }
                val sentName = job.sentName?.ifBlank { "(não enviado)" } ?: "(não enviado)"
                problemRows += "<tr>" +
                    "<td>${escape(job.originalName)}</td>" +
                    "<td>${escape(sentName)}</td>" +
                    "<td>${escape(problem)}</td>" +
                    "<td>${escape(details)}</td>" +
                    "</tr>"
            } else {
                val cell = job.cells.firstOrNull()
                val body = if (cell?.partial == true) {
                    escape(transcript) + "<br><em>" +
                        escape(SttBatchPlan.partialMarker(cell.note)) + "</em>"
                } else {
                    escape(transcript)
                }
                validRows += "<tr>" +
                    "<td>${escape(job.originalName)}</td>" +
                    "<td>$body</td>" +
                    "</tr>"
            }
        }
        val headers = if (multiModel) {
            listOf("Arquivo original") + effectiveNames
        } else {
            listOf("Arquivo original", "Transcrição")
        }
        val main = htmlDocument("Transcrições", validRows, headers, stats)
        val problems = htmlDocument(
            "Transcrições com problemas",
            problemRows,
            if (multiModel) {
                listOf("Arquivo original", "Modelo", "Motivo", "Retorno")
            } else {
                listOf("Arquivo original", "Arquivo enviado", "Motivo", "Retorno")
            },
            stats
        )
        return main to problems
    }

    fun htmlDocument(
        title: String,
        rows: List<String>,
        headers: List<String>,
        stats: List<Pair<String, String>>? = null
    ): String {
        val headerCells = headers.joinToString("") { "<th>${escape(it)}</th>" }
        val statsHtml = if (!stats.isNullOrEmpty()) {
            "<div class=\"stats\">" + stats.joinToString("") { (label, value) ->
                "<span><strong>${escape(label)}:</strong> ${escape(value)}</span>"
            } + "</div>"
        } else {
            ""
        }
        val effectiveRows = if (rows.isEmpty()) {
            listOf("<tr><td colspan=\"${headers.size}\">Nenhum item nesta tabela.</td></tr>")
        } else {
            rows
        }
        val nContent = maxOf(1, headers.size - 1)
        val filenameWidth = 20
        val contentWidth = (100.0 - filenameWidth) / nContent
        val contentWidthText = String.format(Locale.ROOT, "%.2f", contentWidth)
        val colgroup = "<colgroup><col style=\"width: $filenameWidth%\">" +
            (0 until nContent).joinToString("") { "<col style=\"width: $contentWidthText%\">" } +
            "</colgroup>"
        return """
<!doctype html>
<html lang="pt-BR">
<head>
<meta charset="utf-8">
<title>${escape(title)}</title>
<style>
body {
  font-family: Arial, sans-serif;
  background: #101417;
  color: #e8f4f2;
  margin: 24px;
}
h1 { font-size: 24px; margin: 0 0 18px; }
.stats {
  color: #9aa9ad;
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  font-size: 12px;
  margin: -6px 0 14px;
}
.stats span { white-space: nowrap; }
table { border-collapse: collapse; width: 100%; table-layout: fixed; }
th, td {
  border: 1px solid #334047;
  padding: 10px;
  vertical-align: top;
  overflow-wrap: anywhere;
  word-break: break-word;
}
th { background: #182127; text-align: left; }
td:first-child {
  font-family: Consolas, monospace;
  color: #9ee7ff;
  word-break: break-word;
}
td { white-space: pre-wrap; line-height: 1.45; }
</style>
</head>
<body>
<h1>${escape(title)}</h1>
${statsHtml}
<table>
${colgroup}
<thead><tr>$headerCells</tr></thead>
<tbody>
${effectiveRows.joinToString("\n")}
</tbody>
</table>
</body>
</html>
""".trimStart('\n')
    }

    /** `html.escape(s, quote=True)`: apóstrofo vira `&#x27;`, nunca `&#39;`. */
    fun escape(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#x27;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
