package br.gov.sp.pcsp.launcher

import java.util.Locale

/**
 * Tempos de uma rodada de transcrição por arquivos, em milissegundos.
 *
 * O relatório antigo tinha um número só ("Tempo no servidor") que media a
 * JANELA de rede — do início da 1ª requisição até a última resposta lida, com
 * o upload dos arquivos dentro. Este tipo separa o que é o quê:
 *
 *  - [totalMs]: do clique no botão verde até o fim (preparação + envio +
 *    processamento + resposta);
 *  - [firstRequestMs]: do clique até a 1ª requisição sair (a preparação do
 *    primeiro arquivo — os demais são preparados em paralelo, dentro da janela);
 *  - [preparationMs]: soma da preparação (copiar/converter/VAD) dos arquivos;
 *  - [uploadMs]: MEDIDO do início da 1ª requisição até o último byte do último
 *    arquivo ser entregue ao socket (é o custo de rede do envio, e não uma
 *    subtração);
 *  - [serverWindowMs]: 1ª requisição -> última resposta lida (upload + espera +
 *    resposta + processamento);
 *  - [serverProcessingMs]: o que o SERVIDOR informa ter levado com os arquivos
 *    (`total_processing_time_seconds` / `processing_time_seconds`). É a medida
 *    dele — pode ultrapassar a janela do cliente quando há fila/paralelismo no
 *    servidor (medido: outro cliente com um lote de 200 arquivos dividindo a
 *    mesma GPU), por isso NÃO é subtraída da janela para "estimar" rede.
 *
 * Puro (sem Android, UI, rede ou estado) para ser verificável por testes
 * unitários — TranscriptionRunTimingsTest.
 */
data class TranscriptionRunTimings(
    val totalMs: Long,
    val firstRequestMs: Long?,
    val preparationMs: Long,
    val preparedFiles: Int,
    val uploadMs: Long?,
    val serverWindowMs: Long,
    val serverProcessingMs: Long?,
    val serverProcessingFiles: Int,
    val serverAudioMs: Long?
) {
    fun generalEfficiency(audioSeconds: Double): Double = ratio(audioSeconds, totalMs)

    fun windowEfficiency(audioSeconds: Double): Double = ratio(audioSeconds, serverWindowMs)

    /** Eficiência pelo tempo que o servidor reportou; null quando ele não informou. */
    fun serverEfficiency(audioSeconds: Double): Double? =
        serverProcessingMs?.let { ratio(audioSeconds, it) }

    /** Linhas da conta aberta (tempos + eficiências) para o relatório. */
    fun reportLines(audioSeconds: Double): List<String> {
        val lines = mutableListOf<String>()
        lines += "Tempo total (clique -> fim): ${BatchStatsFormat.durationMs(totalMs)}"

        lines += buildString {
            append("- preparação local (copiar/converter/VAD): ${BatchStatsFormat.durationMs(preparationMs)}")
            if (preparedFiles > 0) append(" somando $preparedFiles arquivo(s)")
            firstRequestMs?.let { append("; 1º arquivo pronto em ${BatchStatsFormat.durationMs(it)}") }
        }
        uploadMs?.let {
            lines += "- envio pela rede (upload dos arquivos): ${BatchStatsFormat.durationMs(it)}"
        }
        lines += "- janela de envio + servidor (1º envio -> última resposta): " +
            BatchStatsFormat.durationMs(serverWindowMs)
        val processing = serverProcessingMs
        if (processing == null) {
            lines += "- processamento no servidor: não informado pela resposta"
        } else {
            lines += "- processamento no servidor (reportado por ele): " +
                "${BatchStatsFormat.durationMs(processing)}" +
                if (serverProcessingFiles > 0) " ($serverProcessingFiles arquivo(s))" else ""
        }

        lines += BatchStatsFormat.efficiencyLines(
            audioSeconds = audioSeconds,
            elapsedMs = totalMs,
            serverWindowMs = serverWindowMs,
            serverProcessingMs = serverProcessingMs
        )
        return lines
    }

    private fun ratio(audioSeconds: Double, elapsedMs: Long): Double =
        audioSeconds / (elapsedMs / 1000.0).coerceAtLeast(0.001)
}

/**
 * Acumulador thread-safe dos tempos medidos na rodada: a preparação e o envio
 * rodam em pools paralelos (uma thread por arquivo), então os registros não
 * podem se perder nem se sobrescrever.
 */
class MutableTranscriptionRunTimings {
    private var preparationMs = 0L
    private var preparedFiles = 0
    private var firstRequestAt = 0L
    private var lastUploadWrittenAt = 0L
    private var serverProcessingMs = 0L
    private var serverProcessingFiles = 0
    private var serverAudioMs = 0L
    private var serverAudioFiles = 0

    @Synchronized
    fun recordPreparation(elapsedMs: Long) {
        preparationMs += elapsedMs.coerceAtLeast(0L)
        preparedFiles++
    }

    /** Início da 1ª requisição (só a primeira conta para a janela de envio). */
    @Synchronized
    fun recordRequestStarted(at: Long) {
        if (firstRequestAt == 0L || at < firstRequestAt) firstRequestAt = at
    }

    /** Último byte do último arquivo entregue ao socket (fim do upload). */
    @Synchronized
    fun recordUploadWritten(at: Long) {
        if (at > lastUploadWrittenAt) lastUploadWrittenAt = at
    }

    @Synchronized
    fun recordServerTiming(timing: SttResponseParsers.ServerTiming) {
        serverProcessingMs += (timing.processingSeconds * 1000.0).toLong().coerceAtLeast(0L)
        serverProcessingFiles++
        if (timing.audioSeconds > 0.0) {
            serverAudioMs += (timing.audioSeconds * 1000.0).toLong()
            serverAudioFiles++
        }
    }

    @Synchronized
    fun snapshot(totalMs: Long, firstRequestMs: Long?, serverWindowMs: Long): TranscriptionRunTimings =
        TranscriptionRunTimings(
            totalMs = totalMs,
            firstRequestMs = firstRequestMs,
            preparationMs = preparationMs,
            preparedFiles = preparedFiles,
            uploadMs = if (firstRequestAt > 0L && lastUploadWrittenAt >= firstRequestAt) {
                lastUploadWrittenAt - firstRequestAt
            } else {
                null
            },
            serverWindowMs = serverWindowMs,
            serverProcessingMs = serverProcessingMs.takeIf { serverProcessingFiles > 0 },
            serverProcessingFiles = serverProcessingFiles,
            serverAudioMs = serverAudioMs.takeIf { serverAudioFiles > 0 }
        )
}

/**
 * Formatadores e bloco final de estatísticas do lote, espelho do SIG Windows
 * (`src/log_formatting.py` + `_queue_batch_totals_lines`/`_report_batch_summary`
 * em `src/sig_app.py`): mesmos rótulos e formatos, para a estatística do fim do
 * trabalho ser lida igual nos dois apps.
 *
 * Bloco final (Windows):
 * ```
 * ==========
 * Total de arquivos: 1
 * Total áudio: 46m19s
 * Tamanho total: 84.8 MB
 * Eficiência geral: 30.2x (1min 32s)
 * Eficiência do servidor: 46.2x (1min 0s)
 * Eficiência da GPU: 46.6x (59.7s)
 * ==========
 * ```
 *
 * Puro (sem Android/UI/rede), verificado por TranscriptionRunTimingsTest com os
 * vetores dos testes do Windows (`test_batch_totals.py`/`test_server_progress.py`).
 */
object BatchStatsFormat {

    /** Separador do bloco (`BATCH_SUMMARY_SEPARATOR` do Windows). */
    const val SEPARATOR = "=========="

    /**
     * `format_duration` do Windows: `<60s` -> `"59.7s"`; `<3600s` ->
     * `"1min 32s"`; daí em diante `"1h 5min"` (segundos descartados).
     */
    fun duration(seconds: Double): String {
        val safe = if (seconds.isFinite()) maxOf(0.0, seconds) else 0.0
        if (safe < 60.0) return String.format(Locale.US, "%.1fs", safe)
        val minutesTotal = safe / 60.0
        if (minutesTotal < 60.0) {
            return String.format(Locale.US, "%dmin %.0fs", minutesTotal.toInt(), safe % 60.0)
        }
        val hours = minutesTotal / 60.0
        return String.format(Locale.US, "%dh %dmin", hours.toInt(), (minutesTotal % 60.0).toInt())
    }

    /** [duration] para milissegundos (a unidade dos tempos medidos no Android). */
    fun durationMs(milliseconds: Long): String = duration(milliseconds / 1000.0)

    /**
     * `format_audio_total` do Windows: `1h27m12s` / `1m30s` / `45s`
     * (trunca os decimais; minutos/segundos com dois dígitos quando há hora).
     */
    fun audioTotal(seconds: Double): String {
        val total = if (seconds.isFinite()) maxOf(0.0, seconds).toLong() else 0L
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val secs = total % 60
        return when {
            hours > 0 -> String.format(Locale.US, "%dh%02dm%02ds", hours, minutes, secs)
            minutes > 0 -> String.format(Locale.US, "%dm%02ds", minutes, secs)
            else -> "${secs}s"
        }
    }

    /**
     * `format_total_size` do Windows: base 1024, uma casa, sem ",0"
     * (`325 MB`, `1.4 MB`, `512 B`). É o formato do bloco de estatísticas;
     * as telas de download seguem em `DownloadSizeFormat` (decimal).
     */
    fun totalSize(bytes: Long): String {
        var value = bytes.coerceAtLeast(0L).toDouble()
        val units = arrayOf("B", "KB", "MB", "GB")
        for ((index, unit) in units.withIndex()) {
            if (value < 1024.0 || index == units.lastIndex) {
                val text = if (unit == "B") {
                    "${value.toInt()} B"
                } else {
                    String.format(Locale.US, "%.1f %s", value, unit)
                }
                return text.replace(".0 ", " ")
            }
            value /= 1024.0
        }
        return String.format(Locale.US, "%.1f GB", value).replace(".0 ", " ")
    }

    /**
     * `format_efficiency_line` do Windows: `"Eficiência geral: 30.2x (1min 32s)"`.
     * O período entre parênteses é [duration] do intervalo usado na conta;
     * sem período conhecido, só o valor (`"Eficiência geral: 30.2x"`).
     */
    fun efficiencyLine(label: String, speed: Double, periodSeconds: Double? = null): String {
        val valor = if (speed.isFinite()) maxOf(0.0, speed) else 0.0
        val texto = StringBuilder(String.format(Locale.US, "%s: %.1fx", label, valor))
        if (periodSeconds != null && periodSeconds > 0.0 && periodSeconds.isFinite()) {
            texto.append(" (").append(duration(periodSeconds)).append(")")
        }
        return texto.toString()
    }

    /**
     * As três eficiências do bloco final, com o mesmo portão do Windows: as do
     * servidor só aparecem com os tempos reais reportados por ele.
     *  - geral: áudio ÷ tempo total (clique -> fim);
     *  - servidor: áudio ÷ janela de envio+servidor (a sessão inteira);
     *  - GPU: áudio ÷ processamento reportado pelo servidor (inferência).
     *
     * O numerador da GPU é o áudio que o SERVIDOR reportou ([serverAudioSeconds])
     * quando conhecido; senão o áudio enviado.
     */
    fun efficiencyLines(
        audioSeconds: Double,
        elapsedMs: Long,
        serverWindowMs: Long?,
        serverProcessingMs: Long?,
        serverAudioSeconds: Double? = null
    ): List<String> {
        val lines = mutableListOf(
            efficiencyLine("Eficiência geral", ratio(audioSeconds, elapsedMs), elapsedMs / 1000.0)
        )
        if (serverWindowMs != null && serverWindowMs > 0L && serverProcessingMs != null) {
            lines += efficiencyLine(
                "Eficiência do servidor",
                ratio(audioSeconds, serverWindowMs),
                serverWindowMs / 1000.0
            )
        }
        if (serverProcessingMs != null && serverProcessingMs > 0L) {
            lines += efficiencyLine(
                "Eficiência da GPU",
                ratio(serverAudioSeconds ?: audioSeconds, serverProcessingMs),
                serverProcessingMs / 1000.0
            )
        }
        return lines
    }

    /**
     * Linhas de totais do envio (a MESMA função dos dois lugares no Windows):
     * separador de abertura + arquivos/áudio/tamanho. Com VAD, o áudio mostra
     * o antes -> depois: `Total áudio: 12m15s (VAD -> 10m40s)` — [audioSeconds]
     * é o total PÓS-VAD e [audioBeforeVadSeconds] o que entrou no filtro.
     */
    fun totalsLines(
        fileCount: Int,
        audioSeconds: Double,
        sentBytes: Long,
        audioBeforeVadSeconds: Double? = null
    ): List<String> {
        val audioText = if (audioBeforeVadSeconds != null && audioBeforeVadSeconds > audioSeconds) {
            "Total áudio: ${audioTotal(audioBeforeVadSeconds)} (VAD -> ${audioTotal(audioSeconds)})"
        } else {
            "Total áudio: ${audioTotal(audioSeconds)}"
        }
        return listOf(
            SEPARATOR,
            "Total de arquivos: $fileCount",
            audioText,
            "Tamanho total: ${totalSize(sentBytes)}"
        )
    }

    /**
     * Bloco final completo do lote (`_report_batch_summary` do Windows):
     * totais + eficiências + separador de fecho. [audioSeconds] é o total de
     * áudio PÓS-VAD (o mesmo do "Total áudio"); [elapsedMs] é o tempo total
     * do clique ao fim.
     */
    fun summaryBlockLines(
        fileCount: Int,
        audioSeconds: Double,
        sentBytes: Long,
        elapsedMs: Long,
        audioBeforeVadSeconds: Double? = null,
        serverWindowMs: Long? = null,
        serverProcessingMs: Long? = null,
        serverAudioSeconds: Double? = null
    ): List<String> =
        totalsLines(fileCount, audioSeconds, sentBytes, audioBeforeVadSeconds) +
            efficiencyLines(
                audioSeconds = audioSeconds,
                elapsedMs = elapsedMs,
                serverWindowMs = serverWindowMs,
                serverProcessingMs = serverProcessingMs,
                serverAudioSeconds = serverAudioSeconds
            ) +
            SEPARATOR

    /**
     * Valor de "VAD — voz detectada" do HTML do Windows: `"X.Xs / Y.Ys (P%)"`
     * (áudio mantido ÷ áudio total). No Android os dois tempos vêm das amostras
     * mantidas/originais do filtro (16 kHz). Sem total medido, `null` (a linha
     * não sai — nunca um texto-placeholder).
     */
    fun vadSpeechText(filteredMs: Long, originalMs: Long): String? =
        if (originalMs > 0L) {
            String.format(
                Locale.US, "%.1fs / %.1fs (%.0f%%)",
                filteredMs / 1000.0, originalMs / 1000.0, filteredMs * 100.0 / originalMs
            )
        } else {
            null
        }

    private fun ratio(audioSeconds: Double, elapsedMs: Long): Double =
        audioSeconds / (elapsedMs / 1000.0).coerceAtLeast(0.001)
}
