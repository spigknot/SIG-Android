package br.gov.sp.pcsp.launcher

import java.util.Locale

/**
 * INT-41 — **aviso antes de gerar documento com trecho a conferir**.
 *
 * A regra é pura: lê o texto ATUAL da caixa de transcrição, reconhece só
 * linhas que o próprio app escreve e devolve os trechos encontrados, o offset
 * do primeiro e a mensagem do diálogo. Quem mostra o diálogo e leva o cursor
 * é a Activity; nada aqui guarda estado, preferência ou "já conferido" —
 * apagar a linha do aviso é o que conta como conferido.
 *
 * Os formatos reconhecidos nascem das MESMAS funções que os criam, para
 * criador e detector não se separarem:
 * - marca da INT-40 (`speechMark`/`markClock`), usada pelo ao vivo pelo
 *   servidor;
 * - intervalo sem transcrição do ao vivo pelo servidor
 *   (`liveServerMissingRange`), com um dos três motivos que o app emite;
 * - intervalo sem transcrição do Whisper (`whisperMissingRangeNote`).
 *
 * O casamento é por LINHA inteira e reconfere o texto contra o formatador
 * canônico: uma frase comum que contenha "confira" ou "sem transcrição" não
 * dispara nada. Sem Android, sem I/O, sem relógio.
 */
object TranscriptReviewWarnings {

    /** Origem reconhecida de um trecho a conferir. */
    enum class Kind { SPEECH_MARK, MISSING_RANGE }

    /** Linha reconhecida; `start` é o índice do primeiro caractere dela no texto. */
    data class Finding(val kind: Kind, val start: Int)

    /** Resultado da leitura do texto atual da caixa. */
    data class Review(val findings: List<Finding>) {
        val needsReview: Boolean get() = findings.isNotEmpty()
        val count: Int get() = findings.size

        /** Só faltas de transcrição (nenhuma marca de fala não detectada). */
        val onlyMissingRanges: Boolean
            get() = findings.isNotEmpty() && findings.all { it.kind == Kind.MISSING_RANGE }

        /** Onde o cursor deve cair no botão "Conferir". */
        val firstOffset: Int get() = findings.firstOrNull()?.start ?: 0
    }

    /** Motivos de intervalo sem transcrição criados pelo ao vivo pelo servidor. */
    const val LIVE_SERVER_FAILURE_REASON: String = "falha no servidor"
    const val LIVE_SERVER_EMPTY_REASON: String = "o servidor não devolveu texto"
    const val LIVE_SERVER_CANCELLED_REASON: String = "cancelado"

    private val liveServerReasons = setOf(
        LIVE_SERVER_FAILURE_REASON,
        LIVE_SERVER_EMPTY_REASON,
        LIVE_SERVER_CANCELLED_REASON,
    )

    private val liveServerGapPattern =
        Regex("""^\(([^()\r\n]+); sem transcrição (\d+)-(\d+) ms\)$""")

    private val whisperGapPattern =
        Regex("""^trecho (\d+) parcial na rota (\S+) \(([^\r\n]+); sem transcrição (\d+)-(\d+) ms\)$""")

    private val speechMarkPattern =
        Regex("""^\(confira: o app não detectou fala entre ([0-9]+:[0-9]{2}(?::[0-9]{2})?) e ([0-9]+:[0-9]{2}(?::[0-9]{2})?)\)$""")

    /**
     * Relógio do aviso de conferência: `MM:SS` (segundos truncados) até uma
     * hora e `H:MM:SS` a partir de uma hora. Mesmo texto de `liveServerMarkClock`.
     */
    fun markClock(ms: Long): String {
        val totalSeconds = ms.coerceAtLeast(0L) / 1000L
        val h = totalSeconds / 3600L
        val m = (totalSeconds % 3600L) / 60L
        val sec = totalSeconds % 60L
        return if (h >= 1L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        } else {
            String.format(Locale.US, "%02d:%02d", m, sec)
        }
    }

    /** INT-40 — linha que acompanha o texto do servidor quando o detector disse `NO_SPEECH`. */
    fun speechMark(startMs: Long, endMs: Long): String =
        "(confira: o app não detectou fala entre ${markClock(startMs)} e ${markClock(endMs)})"

    /** Intervalo do ao vivo pelo servidor que ficou sem transcrição (linha inteira). */
    fun liveServerMissingRange(reason: String, startMs: Long, endMs: Long): String =
        "($reason; sem transcrição $startMs-$endMs ms)"

    /** Nota de intervalo sem transcrição do Whisper (a linha de `outcome.message`). */
    fun whisperMissingRangeNote(
        trecho: Int,
        rota: String,
        motivo: String,
        startMs: Long,
        endMs: Long,
    ): String = "trecho $trecho parcial na rota $rota ($motivo; sem transcrição $startMs-$endMs ms)"

    /** Lê o texto atual da caixa e devolve os trechos a conferir, na ordem em que aparecem. */
    fun review(text: String): Review {
        val findings = ArrayList<Finding>()
        var start = 0
        while (start <= text.length) {
            var end = text.indexOf('\n', start)
            if (end < 0) end = text.length
            var lineEnd = end
            if (lineEnd > start && text[lineEnd - 1] == '\r') lineEnd--
            val kind = kindOf(text.substring(start, lineEnd))
            if (kind != null) findings.add(Finding(kind, start))
            if (end == text.length) break
            start = end + 1
        }
        return Review(findings)
    }

    /**
     * Texto do diálogo. Com qualquer marca de fala não detectada, avisa das
     * duas possibilidades (voz muito baixa pode estar certa; sem fala o modelo
     * pode ter inventado). Só com intervalos faltando, diz que falta texto —
     * sem falar em frase inventada. Sem aviso, não há diálogo (texto vazio).
     */
    fun message(review: Review): String {
        if (!review.needsReview) return ""
        return if (review.onlyMissingRanges) {
            "A transcrição tem ${review.count} trecho(s) para conferir. " +
                "Falta texto naqueles intervalos. Confira antes de gerar."
        } else {
            "A transcrição tem ${review.count} trecho(s) para conferir. " +
                "Frases ditas em voz muito baixa podem estar certas, mas em trechos sem fala " +
                "o modelo pode ter inventado texto. Confira antes de gerar."
        }
    }

    private fun kindOf(line: String): Kind? {
        speechMarkPattern.matchEntire(line)?.let { match ->
            val start = parseClockMs(match.groupValues[1])
            val end = parseClockMs(match.groupValues[2])
            if (start != null && end != null && speechMark(start, end) == line) {
                return Kind.SPEECH_MARK
            }
        }
        liveServerGapPattern.matchEntire(line)?.let { match ->
            val reason = match.groupValues[1]
            val start = match.groupValues[2].toLongOrNull()
            val end = match.groupValues[3].toLongOrNull()
            if (reason in liveServerReasons && start != null && end != null &&
                liveServerMissingRange(reason, start, end) == line
            ) {
                return Kind.MISSING_RANGE
            }
        }
        whisperGapPattern.matchEntire(line)?.let { match ->
            val trecho = match.groupValues[1].toIntOrNull()
            val rota = match.groupValues[2]
            val motivo = match.groupValues[3]
            val start = match.groupValues[4].toLongOrNull()
            val end = match.groupValues[5].toLongOrNull()
            if (trecho != null && start != null && end != null &&
                whisperMissingRangeNote(trecho, rota, motivo, start, end) == line
            ) {
                return Kind.MISSING_RANGE
            }
        }
        return null
    }

    private fun parseClockMs(clock: String): Long? {
        val parts = clock.split(':')
        val h = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
        val m = parts[parts.size - 2].toLongOrNull() ?: return null
        val sec = parts[parts.size - 1].toLongOrNull() ?: return null
        return h * 3_600_000L + m * 60_000L + sec * 1_000L
    }
}
