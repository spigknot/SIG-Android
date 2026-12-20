package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState

/**
 * ASW7A §2.3/§2.6 — **trilha final** do modo "ao vivo como prévia".
 *
 * Cada bloco fechado pelo [PreviewBlockSegmenter] é decodificado UMA vez pelo
 * caminho de arquivo da rota da sessão (ORT `aoVivo=false` / whisper.cpp) e o
 * texto entra só nesta trilha. Ela é independente do contrato ao vivo
 * (ASW-LA2): o texto de bloco NUNCA passa pelo `LocalAgreement` nem entra no
 * `COMMITTED` da prévia. A prévia é exibida em estilo provisório e não é
 * exportável como final.
 *
 * Regras:
 * - falha de I/O: uma única retentativa do MESMO bloco; segunda falha vira
 *   `FAILED` (a trilha termina `PARTIAL`, nunca some com o trecho);
 * - loop/truncamento do decodificador: bloco `PARTIAL` (mantém o texto
 *   disponível e marca o trecho);
 * - sucesso com texto: `SUCCESS`; sem texto: `NO_SPEECH` (trecho válido, não é
 *   parcial);
 * - terminal honesto (`SUCCESS`/`NO_SPEECH`/`PARTIAL`/`CANCELLED`/`ERROR`):
 *   `SUCCESS` exige todos os blocos resolvidos, partição contígua `[0, fim]`,
 *   sem parcial/falha e sem truncamento/loop; `NO_SPEECH` exige nenhum bloco
 *   com fala; `PARTIAL` cobre bloco parcial/falho ou lacuna de cobertura;
 *   `CANCELLED`/`ERROR` vêm do contrato da sessão;
 * - exportação/cópia/fulltext usam só esta trilha; cada trecho parcial sai
 *   com marcador `[PARCIAL mm:ss-mm:ss]` (texto entre parênteses quando houver).
 *
 * Sem Android, sem I/O e sem relógio: puro e determinístico.
 */
class PreviewBlockFinalTrack(
    private val padSamplesLast: Long = 300L * 16L,
) {
    private val list = ArrayList<PreviewBlockRecord>()
    private var cancelled = false
    private var sessionError: String? = null
    private var endSample: Long = 0L
    private var terminalCache: JobTerminalState? = null
    private var exportCache: String? = null

    /** Todos os blocos em ordem de fechamento. */
    val blocks: List<PreviewBlockRecord> get() = list

    /** Último fim lógico coberto (amostras absolutas). */
    val endSampleLogical: Long get() = endSample

    val isCancelled: Boolean get() = cancelled
    val error: String? get() = sessionError

    fun indexOfFirstInFlight(): Int = list.indexOfFirst { it.state == PreviewBlockState.IN_FLIGHT }

    fun pendingCount(): Int = list.count { it.state == PreviewBlockState.PENDING }

    fun inFlightOrPendingCount(): Int = list.count {
        it.state == PreviewBlockState.PENDING || it.state == PreviewBlockState.IN_FLIGHT
    }

    /** Registra um bloco fechado pelo segmentador; recusa sobreposição/duplicata. */
    fun addClosed(window: PreviewBlockWindow): PreviewBlockRecord {
        require(window.weSample > window.wsSample) { "bloco vazio: ${window.wsSample}-${window.weSample}" }
        val next = list.size
        if (next > 0) {
            val prev = list[next - 1]
            require(window.wsSample == prev.weSample) {
                "partição não contígua no bloco $next: ws=${window.wsSample} != prev.we=${prev.weSample}"
            }
        } else {
            require(window.wsSample == 0L) { "primeiro bloco deve começar em 0, veio ${window.wsSample}" }
        }
        val rec = PreviewBlockRecord(
            index = next,
            wsSample = window.wsSample,
            weSample = window.weSample,
            close = window.close,
            // O pad de 300 ms é do clique em Parar; o EOF natural e os blocos
            // fechados por pausa/teto/corte do Parar não recebem zeros (o banco
            // `arquivo` da ASW6B5 foi decodificado com pad=0).
            padSamples = if (window.close == PreviewBlockClose.STOP) padSamplesLast else 0L,
        )
        list.add(rec)
        endSample = window.weSample
        invalidate()
        return rec
    }

    /**
     * Bloco que fecha no Parar/EOF mas foi deliberadamente NÃO decodificado
     * (orçamento do Parar esgotado): entra como `PARTIAL` marcado, nunca como
     * prévia e nunca some da trilha.
     */
    fun addUnprocessed(window: PreviewBlockWindow, motivo: String): PreviewBlockRecord {
        val rec = addClosed(window)
        val updated = rec.copy(state = PreviewBlockState.PARTIAL, error = motivo, done = true)
        list[rec.index] = updated
        invalidate()
        return updated
    }

    /** Marca o bloco para decodificação. Só o primeiro `PENDING` pode iniciar. */
    fun beginDecode(index: Int): PreviewBlockRecord {
        require(index in list.indices) { "bloco inexistente: $index" }
        val rec = list[index]
        val firstPending = list.firstOrNull { it.state == PreviewBlockState.PENDING }
            ?: error("sem bloco pendente")
        require(firstPending.index == index) { "bloco $index fora de ordem (pendente: ${firstPending.index})" }
        val next = rec.copy(state = PreviewBlockState.IN_FLIGHT, attempts = rec.attempts + 1)
        list[index] = next
        invalidate()
        return next
    }

    /**
     * Conclui a decodificação em voo. `IO_FAILED` na primeira tentativa volta o
     * bloco a `PENDING` para a ÚNICA retentativa; qualquer outra falha encerra o
     * bloco como `FAILED`; loop/truncamento em `SUCCESS` vira `PARTIAL`.
     */
    fun completeDecode(index: Int, decode: PreviewBlockDecode): PreviewBlockRecord {
        require(index in list.indices) { "bloco inexistente: $index" }
        val rec = list[index]
        require(rec.state == PreviewBlockState.IN_FLIGHT) { "bloco $index não está em voo (estado=${rec.state})" }
        val base = rec.copy(decodeS = decode.decodeS, route = decode.route)
        val updated = when (decode.kind) {
            PreviewBlockDecodeKind.SUCCESS -> {
                if (decode.loopAborted || decode.truncated) {
                    base.copy(
                        state = PreviewBlockState.PARTIAL,
                        text = cleanText(decode.text),
                        loopAborted = decode.loopAborted,
                        truncado = decode.truncated,
                        error = decode.error,
                        done = true,
                    )
                } else {
                    base.copy(state = PreviewBlockState.SUCCESS, text = cleanText(decode.text), done = true)
                }
            }
            PreviewBlockDecodeKind.NO_SPEECH -> base.copy(
                state = PreviewBlockState.NO_SPEECH, text = "", done = true,
                loopAborted = decode.loopAborted, truncado = decode.truncated,
            )
            PreviewBlockDecodeKind.IO_FAILED -> {
                if (rec.attempts <= 1) {
                    base.copy(state = PreviewBlockState.PENDING, error = decode.error ?: "falha de I/O")
                } else {
                    base.copy(state = PreviewBlockState.FAILED, error = decode.error ?: "falha de I/O", done = true)
                }
            }
            PreviewBlockDecodeKind.FAILED -> base.copy(
                state = PreviewBlockState.FAILED, error = decode.error ?: "falha no decode", done = true,
            )
            PreviewBlockDecodeKind.CANCELLED -> base.copy(
                state = PreviewBlockState.CANCELLED, error = decode.error ?: "cancelado", done = true,
            )
        }
        list[index] = updated
        invalidate()
        return updated
    }

    /** Marca a sessão como cancelada/erro (terminal do contrato ao vivo). */
    fun markSession(cancelled: Boolean = false, error: String? = null) {
        if (cancelled) this.cancelled = true
        if (error != null) this.sessionError = error
        invalidate()
    }

    /**
     * Terminal honesto da trilha final. [endSample] é o fim lógico da sessão
     * (finalAudioEnd no Parar; total capturado no EOF).
     */
    fun terminal(endSample: Long = this.endSample): JobTerminalState {
        terminalCache?.let { if (endSample == this.endSample) return it }
        val state = computeTerminal(endSample)
        terminalCache = state
        return state
    }

    private fun computeTerminal(end: Long): JobTerminalState {
        if (cancelled) return JobTerminalState.CANCELLED
        if (sessionError != null) return JobTerminalState.ERROR
        if (list.any { it.state == PreviewBlockState.PENDING || it.state == PreviewBlockState.IN_FLIGHT }) {
            return JobTerminalState.ERROR
        }
        if (list.any { it.state == PreviewBlockState.CANCELLED }) return JobTerminalState.CANCELLED
        val partial = list.any {
            it.state == PreviewBlockState.PARTIAL || it.state == PreviewBlockState.FAILED ||
                it.loopAborted || it.truncado
        }
        val contiguous = isContiguous(end)
        val hasSpeech = list.any { it.state == PreviewBlockState.SUCCESS && it.text.isNotBlank() }
        return when {
            !contiguous || partial -> JobTerminalState.PARTIAL
            hasSpeech -> JobTerminalState.SUCCESS
            else -> JobTerminalState.NO_SPEECH
        }
    }

    /** `true` se os blocos particionam `[0, end]` sem lacuna nem sobreposição. */
    fun isContiguous(end: Long = endSample): Boolean {
        if (list.isEmpty()) return end <= 0L
        if (list[0].wsSample != 0L) return false
        if (list.last().weSample != end) return false
        for (i in 1 until list.size) if (list[i].wsSample != list[i - 1].weSample) return false
        return true
    }

    /**
     * Texto final para exportação/cópia/fulltext: só blocos da trilha final.
     * Trecho parcial/falho sai com marcador; trecho sem fala não sai; nunca há
     * texto de prévia.
     */
    fun exportText(endSample: Long = this.endSample): String {
        exportCache?.let { if (endSample == this.endSample) return it }
        val out = StringBuilder()
        for (b in list) appendPiece(out, pieceFor(b))
        // Lacuna final (sessão sem bloco até end): marca o trecho não transcrito.
        val coveredEnd = list.lastOrNull()?.weSample ?: 0L
        if (endSample > coveredEnd) appendPiece(out, marker(coveredEnd, endSample))
        val result = out.toString()
        exportCache = result
        return result
    }

    /**
     * Texto para a TELA durante a sessão: só o prefixo de blocos já resolvidos
     * (SUCCESS/NO_SPEECH/PARTIAL/FAILED/CANCELLED) até o primeiro bloco ainda
     * pendente/em voo. O trecho restante é mostrado pela prévia (estilo
     * provisório) — nunca uma prévia exportada como final.
     */
    fun displayFinalText(): String {
        val out = StringBuilder()
        for (b in list) {
            if (b.state == PreviewBlockState.PENDING || b.state == PreviewBlockState.IN_FLIGHT) break
            appendPiece(out, pieceFor(b))
        }
        return out.toString()
    }

    private fun pieceFor(b: PreviewBlockRecord): String = when (b.state) {
        PreviewBlockState.SUCCESS, PreviewBlockState.NO_SPEECH -> b.text
        PreviewBlockState.PARTIAL, PreviewBlockState.FAILED, PreviewBlockState.CANCELLED -> {
            val m = marker(b.wsSample, b.weSample)
            if (b.text.isBlank()) m else "${b.text} $m"
        }
        PreviewBlockState.PENDING, PreviewBlockState.IN_FLIGHT -> marker(b.wsSample, b.weSample)
    }

    private fun appendPiece(out: StringBuilder, piece: String) {
        if (piece.isBlank()) return
        if (out.isNotEmpty()) out.append(' ')
        out.append(piece)
    }

    /** Texto final exato (sem marcadores), usado na comparação byte a byte. */
    fun finalTextWithoutMarkers(): String =
        list.joinToString(" ") { it.text.trim() }.trim().replace(Regex("\\s+"), " ")

    private fun marker(ws: Long, we: Long): String = "[PARCIAL ${clock(ws)}-${clock(we)}]"

    private fun clock(sample: Long): String {
        var s = sample / 16_000L
        val h = s / 3600L
        s %= 3600L
        val m = s / 60L
        val sec = s % 60L
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(java.util.Locale.US, "%02d:%02d", m, sec)
    }

    private fun cleanText(s: String): String = s.trim().replace(Regex("\\s+"), " ")

    private fun invalidate() {
        terminalCache = null
        exportCache = null
    }
}

/** Estado de um bloco da trilha final. */
enum class PreviewBlockState { PENDING, IN_FLIGHT, SUCCESS, NO_SPEECH, PARTIAL, FAILED, CANCELLED }

/** Registro imutável de um bloco da trilha final. */
data class PreviewBlockRecord(
    val index: Int,
    val wsSample: Long,
    val weSample: Long,
    val close: PreviewBlockClose,
    val padSamples: Long = 0L,
    val state: PreviewBlockState = PreviewBlockState.PENDING,
    val text: String = "",
    val attempts: Int = 0,
    val decodeS: Double = 0.0,
    val route: String? = null,
    val loopAborted: Boolean = false,
    val truncado: Boolean = false,
    val error: String? = null,
    val done: Boolean = false,
) {
    val durationMs: Long get() = (weSample - wsSample) * 1000L / 16_000L
    /** Janela decodificada: bloco + pad de zeros do Parar/EOF. */
    val decodeSamples: Long get() = weSample - wsSample + padSamples
}

/** Desfecho do decode de um bloco (contrato puro do adaptador de motor). */
data class PreviewBlockDecode(
    val kind: PreviewBlockDecodeKind,
    val text: String = "",
    val loopAborted: Boolean = false,
    val truncated: Boolean = false,
    val error: String? = null,
    val decodeS: Double = 0.0,
    val route: String? = null,
)

/** Classificação do desfecho de um bloco; `IO_FAILED` é o único retentável. */
enum class PreviewBlockDecodeKind { SUCCESS, NO_SPEECH, IO_FAILED, FAILED, CANCELLED }
