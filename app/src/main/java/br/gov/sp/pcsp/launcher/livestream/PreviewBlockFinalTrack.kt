package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState

/**
 * ASW7A §2.3/§2.6 + ASW7A2 §2.1/§2.4 — **trilha final** do modo "ao vivo como prévia".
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
 * - ASW7A2 §2.1: bloco sem fala (`hasSpeech=false` da porta do segmentador)
 *   entra direto como `NO_SPEECH` **sem decodificar** (`attempts=0`,
 *   `decodeS=0`), não entra no texto final e não ocupa o motor;
 * - ASW7A2 §2.4 (conclusão depois do terminal): no Parar, fatias cortadas pelo
 *   orçamento entram `CONCLUDING` (marcadas, decodificáveis depois) e
 *   pendências da fila continuam `PENDING`; enquanto houver aberto com o Parar
 *   pedido o terminal é `PARTIAL` (nunca `ERROR`); a conclusão decodifica os
 *   abertos a partir do áudio da sessão e substitui as marcas; o terminal real
 *   sai uma única vez em [takeFinalComplete];
 * - terminal honesto (`SUCCESS`/`NO_SPEECH`/`PARTIAL`/`CANCELLED`/`ERROR`):
 *   `SUCCESS` exige todos os blocos resolvidos, partição contígua `[0, fim]`,
 *   sem parcial/falha e sem truncamento/loop; `NO_SPEECH` exige nenhum bloco
 *   com fala; `PARTIAL` cobre bloco parcial/falho, lacuna de cobertura ou
 *   aberto com Parar pedido; `CANCELLED`/`ERROR` vêm do contrato da sessão;
 * - fatias por turno (ASW7A2 §2.3 — guarda de atraso): `beginDecode(index,
 *   upToSample)` decodifica só um prefixo `[decodedUntil, upTo)` e acumula o
 *   texto; o bloco só fica `done` quando cobre `weSample`. Nada é descartado;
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
    private var stopRequested = false
    private var stopTailStart: Int = -1
    private var finalCompleteEmitted = false

    /** Todos os blocos em ordem de fechamento. */
    val blocks: List<PreviewBlockRecord> get() = list

    /** Último fim lógico coberto (amostras absolutas). */
    val endSampleLogical: Long get() = endSample

    val isCancelled: Boolean get() = cancelled
    val error: String? get() = sessionError

    /** O Parar foi pedido (o terminal com aberto passa a ser `PARTIAL`, não `ERROR`). */
    val isStopRequested: Boolean get() = stopRequested

    /** Há aberto (pendente/em voo/concluindo) que a conclusão precisa decodificar. */
    fun conclusionPending(): Boolean = stopRequested && list.any { isOpen(it.state) }

    /** Nº de blocos abertos (qualquer tipo) ainda sem desfecho final. */
    fun unresolvedCount(): Int = list.count { isOpen(it.state) }

    /** Blocos `PENDING` (fila normal de decodificação). */
    fun pendingCount(): Int = list.count { it.state == PreviewBlockState.PENDING }

    /** Blocos `CONCLUDING` (fatias cortadas no Parar, marcadas e ainda não decodificadas). */
    fun deferredCount(): Int = list.count { it.state == PreviewBlockState.CONCLUDING }

    fun inFlightOrPendingCount(): Int = list.count {
        it.state == PreviewBlockState.PENDING || it.state == PreviewBlockState.IN_FLIGHT
    }

    /** Fim do áudio já resolvido (blocos concluídos; inclui o prefixo de um bloco em fatias). */
    fun resolvedAudioEndSample(): Long {
        var end = 0L
        for (b in list) {
            when (b.state) {
                PreviewBlockState.PENDING, PreviewBlockState.CONCLUDING -> return end
                PreviewBlockState.IN_FLIGHT -> return maxOf(end, b.decodedUntilSample)
                else -> end = b.weSample
            }
        }
        return end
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
            // ASW7A2 §2.1 — bloco sem fala não precisa do motor: já entra
            // resolvido como NO_SPEECH (não entra no texto final, não custa NPU).
            state = if (window.hasSpeech) PreviewBlockState.PENDING else PreviewBlockState.NO_SPEECH,
            done = !window.hasSpeech,
        )
        list.add(rec)
        endSample = window.weSample
        invalidate()
        return rec
    }

    /**
     * Bloco que fecha no Parar/EOF mas foi deliberadamente NÃO decodificado
     * (orçamento do Parar esgotado): entra como `CONCLUDING` — marcado no texto
     * e decodificável na conclusão depois do terminal (ASW7A2 §2.4). Nunca é
     * prévia e nunca some da trilha.
     */
    fun addDeferred(window: PreviewBlockWindow, motivo: String): PreviewBlockRecord {
        val rec = addClosed(window)
        val updated = rec.copy(
            state = PreviewBlockState.CONCLUDING,
            error = motivo,
            done = false,
            deferred = true,
        )
        list[rec.index] = updated
        invalidate()
        return updated
    }

    /**
     * Bloco que fecha sem fala e foi deliberadamente NÃO decodificado (algum
     * chamador que quer marcar parcial de forma explícita). Mantém o contrato
     * antigo de `PARTIAL` marcado e terminal `PARTIAL`.
     */
    fun addUnprocessed(window: PreviewBlockWindow, motivo: String): PreviewBlockRecord {
        val rec = addClosed(window)
        val updated = rec.copy(state = PreviewBlockState.PARTIAL, error = motivo, done = true)
        list[rec.index] = updated
        invalidate()
        return updated
    }

    /**
     * ASW7E §2.1 — a porta de fala por bloco rejeitou o trecho como
     * `NoSpeech`: o bloco vira `NO_SPEECH` sem decodificar, resolvido e sem
     * texto. Bloco já em voo (decode paralelo do Parar) não muda aqui: o
     * chamador descarta o texto ao ver o resultado da porta. Fatias
     * `CONCLUDING` também são resolvidas (não vão para a conclusão).
     */
    fun markGateNoSpeech(index: Int, route: String = "filterVad"): PreviewBlockRecord {
        require(index in list.indices) { "bloco inexistente: $index" }
        val rec = list[index]
        if (rec.state != PreviewBlockState.PENDING && rec.state != PreviewBlockState.CONCLUDING) return rec
        val updated = rec.copy(
            state = PreviewBlockState.NO_SPEECH,
            text = "",
            done = true,
            decodedUntilSample = rec.weSample,
            route = route,
            error = null,
            deferred = false,
            inFlightEndSample = 0L,
        )
        list[index] = updated
        invalidate()
        return updated
    }

    /**
     * INT-6C §2 — a decodificação voltou vazia (ou falhou) num bloco que NÃO
     * foi confirmado como silêncio pela porta. Ausência de texto/erro nunca é
     * `NoSpeech`: devolve o bloco ao estado anterior para UMA retentativa na
     * mesma rota (o flag `speechRetried` impede laço). Devolve `null` quando a
     * retentativa já foi usada ou o bloco não está em voo.
     */
    fun requeueUnconfirmedSpeech(index: Int): PreviewBlockRecord? {
        require(index in list.indices) { "bloco inexistente: $index" }
        val rec = list[index]
        if (rec.state != PreviewBlockState.IN_FLIGHT || rec.speechRetried) return null
        val back = if (rec.deferred) PreviewBlockState.CONCLUDING else PreviewBlockState.PENDING
        val next = rec.copy(
            state = back,
            speechRetried = true,
            inFlightEndSample = 0L,
            error = null,
        )
        list[index] = next
        invalidate()
        return next
    }

    /** Marca o Parar pedido: aberto passa a terminar `PARTIAL` e a conclusão é devida. */
    fun markStopRequested() {
        stopRequested = true
        invalidate()
    }

    /** Marca o início da cauda de blocos produzida pelo plano do Parar (decodificável no T1). */
    fun markStopTailStart(index: Int = list.size) {
        stopTailStart = index
        invalidate()
    }

    /**
     * ASW7A2 §2.4 — primeiro `PENDING` da cauda do plano do Parar (o bloco
     * aberto fechado no clique), para o T1 decodificar a cauda mesmo com fila
     * anterior pendente (que fica para a conclusão).
     */
    fun firstStopTailPending(): PreviewBlockRecord? {
        if (!stopRequested || stopTailStart !in list.indices) return null
        return (stopTailStart until list.size)
            .firstOrNull { list[it].state == PreviewBlockState.PENDING }
            ?.let { list[it] }
    }

    /**
     * Marca o bloco `index` para decodificação. Só o primeiro `PENDING` (ou o
     * primeiro `CONCLUDING` da fila de conclusão) pode iniciar, na ordem.
     */
    fun beginDecode(index: Int): PreviewBlockRecord = startDecode(index, null)

    /**
     * ASW7A2 §2.3 — inicia um turno de bloco limitado a `upToSample` (guarda de
     * atraso em rota forçada): o prefixo `[decodedUntil, upTo)` é decodificado e
     * o texto é acumulado; o bloco continua `PENDING` até cobrir `weSample`.
     */
    fun beginDecodeUpTo(index: Int, upToSample: Long): PreviewBlockRecord =
        startDecode(index, upToSample.coerceIn(list[index].wsSample, list[index].weSample))

    private fun startDecode(index: Int, upToSample: Long?): PreviewBlockRecord {
        require(index in list.indices) { "bloco inexistente: $index" }
        val rec = list[index]
        val firstPending = list.firstOrNull {
            it.state == PreviewBlockState.PENDING || it.state == PreviewBlockState.CONCLUDING
        } ?: error("sem bloco pendente")
        require(firstPending.index == index) { "bloco $index fora de ordem (pendente: ${firstPending.index})" }
        return markInFlight(rec, upToSample)
    }

    private fun markInFlight(rec: PreviewBlockRecord, upToSample: Long?): PreviewBlockRecord {
        val end = (upToSample ?: rec.weSample).coerceIn(rec.wsSample, rec.weSample)
        require(end > rec.decodedUntilSample) {
            "turno vazio no bloco ${rec.index}: decodedUntil=${rec.decodedUntilSample}, upTo=$end"
        }
        val next = rec.copy(
            state = PreviewBlockState.IN_FLIGHT,
            attempts = rec.attempts + 1,
            inFlightEndSample = end,
        )
        list[rec.index] = next
        invalidate()
        return next
    }

    /**
     * ASW7A2 §2.4 — T1 do Parar: decodifica a **cauda** do plano do Parar (o
     * bloco aberto fechado no clique) mesmo que haja fila anterior pendente; a
     * fila anterior fica para a conclusão (T2). Só o primeiro `PENDING` da
     * cauda pode iniciar.
     */
    fun beginStopTailDecode(index: Int): PreviewBlockRecord {
        require(stopRequested) { "cauda do Parar sem Parar pedido" }
        require(index in list.indices) { "bloco inexistente: $index" }
        require(stopTailStart in 0..index) { "bloco $index fora da cauda do Parar (início=$stopTailStart)" }
        require(list[index].state == PreviewBlockState.PENDING) {
            "bloco $index da cauda não está PENDING (estado=${list[index].state})"
        }
        val firstTailPending = (stopTailStart until list.size)
            .firstOrNull { list[it].state == PreviewBlockState.PENDING }
        require(firstTailPending == index) {
            "bloco $index fora de ordem na cauda (pendente: $firstTailPending)"
        }
        // ASW7E2 §3.1 — a cauda do Parar NÃO exige ser o primeiro PENDING
        // global: a fila anterior fica pendente e vai para a conclusão (T2).
        return markInFlight(list[index], null)
    }

    /**
     * Conclui a decodificação em voo (ou um turno de fatia). `IO_FAILED` na
     * primeira tentativa volta o bloco ao estado anterior para a ÚNICA
     * retentativa; qualquer outra falha encerra o bloco como `FAILED`;
     * loop/truncamento vira `PARTIAL` com o texto acumulado.
     */
    fun completeDecode(index: Int, decode: PreviewBlockDecode): PreviewBlockRecord {
        require(index in list.indices) { "bloco inexistente: $index" }
        val rec = list[index]
        require(rec.state == PreviewBlockState.IN_FLIGHT) { "bloco $index não está em voo (estado=${rec.state})" }
        val from = rec.decodedUntilSample
        val upTo = rec.inFlightEndSample.takeIf { it > from && it <= rec.weSample } ?: rec.weSample
        val base = rec.copy(
            decodeS = rec.decodeS + decode.decodeS,
            route = decode.route ?: rec.route,
            inFlightEndSample = 0L,
        )
        val pieceText = cleanText(decode.text)
        val accumulated = when {
            pieceText.isEmpty() -> rec.text
            rec.text.isBlank() -> pieceText
            else -> "${rec.text} $pieceText"
        }
        fun continueOrFinish(state: PreviewBlockState, text: String): PreviewBlockRecord =
            if (upTo < rec.weSample) {
                val back = if (rec.deferred) PreviewBlockState.CONCLUDING else PreviewBlockState.PENDING
                base.copy(state = back, text = text, decodedUntilSample = upTo, done = false)
            } else {
                base.copy(
                    state = state,
                    text = text,
                    decodedUntilSample = rec.weSample,
                    done = true,
                    deferred = false,
                )
            }
        val updated = when (decode.kind) {
            PreviewBlockDecodeKind.SUCCESS -> {
                if (decode.loopAborted || decode.truncated) {
                    base.copy(
                        state = PreviewBlockState.PARTIAL,
                        text = accumulated,
                        decodedUntilSample = upTo,
                        loopAborted = decode.loopAborted,
                        truncado = decode.truncated,
                        error = decode.error,
                        done = true,
                        deferred = false,
                    )
                } else {
                    continueOrFinish(PreviewBlockState.SUCCESS, accumulated)
                }
            }
            PreviewBlockDecodeKind.NO_SPEECH -> {
                val finalState = if (accumulated.isBlank()) PreviewBlockState.NO_SPEECH
                else PreviewBlockState.SUCCESS
                if (upTo < rec.weSample) {
                    val back = if (rec.deferred) PreviewBlockState.CONCLUDING else PreviewBlockState.PENDING
                    base.copy(
                        state = back,
                        text = accumulated,
                        decodedUntilSample = upTo,
                        done = false,
                        loopAborted = decode.loopAborted,
                        truncado = decode.truncated,
                    )
                } else {
                    base.copy(
                        state = finalState,
                        text = accumulated,
                        decodedUntilSample = rec.weSample,
                        done = true,
                        deferred = false,
                        loopAborted = decode.loopAborted,
                        truncado = decode.truncated,
                    )
                }
            }
            PreviewBlockDecodeKind.IO_FAILED -> {
                if (!rec.ioRetried) {
                    val back = if (rec.deferred) PreviewBlockState.CONCLUDING else PreviewBlockState.PENDING
                    base.copy(
                        state = back,
                        error = decode.error ?: "falha de I/O",
                        ioRetried = true,
                    )
                } else {
                    base.copy(
                        state = PreviewBlockState.FAILED,
                        text = accumulated,
                        error = decode.error ?: "falha de I/O",
                        done = true,
                        deferred = false,
                    )
                }
            }
            PreviewBlockDecodeKind.FAILED -> base.copy(
                state = PreviewBlockState.FAILED,
                text = accumulated,
                error = decode.error ?: "falha no decode",
                done = true,
                deferred = false,
            )
            PreviewBlockDecodeKind.CANCELLED -> base.copy(
                state = PreviewBlockState.CANCELLED,
                text = accumulated,
                error = decode.error ?: "cancelado",
                done = true,
                deferred = false,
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
     * ASW7A2 §2.4 — interrompe a conclusão (cancelamento/erro/saída da tela):
     * os abertos viram `CANCELLED` com o motivo, a sessão fica cancelada e o
     * terminal é `CANCELLED` (honesto); as marcas que restaram ficam visíveis.
     */
    fun abortConclusion(reason: String, cancelled: Boolean = true) {
        if (cancelled) this.cancelled = true
        else if (reason.isNotBlank()) this.sessionError = reason
        for (i in list.indices) {
            val b = list[i]
            if (isOpen(b.state)) {
                list[i] = b.copy(
                    state = PreviewBlockState.CANCELLED,
                    error = reason.ifBlank { "conclusão interrompida" },
                    done = true,
                    inFlightEndSample = 0L,
                    deferred = false,
                )
            }
        }
        invalidate()
    }

    /**
     * Terminal honesto da trilha final. [endSample] é o fim lógico da sessão
     * (finalAudioEnd no Parar; total capturado no EOF).
     */
    fun terminal(endSample: Long = this.endSample, stopPending: Boolean = false): JobTerminalState {
        if (!stopPending) terminalCache?.let { if (endSample == this.endSample) return it }
        val state = computeTerminal(endSample, stopPending)
        if (!stopPending) terminalCache = state
        return state
    }

    private fun computeTerminal(end: Long, stopPending: Boolean): JobTerminalState {
        if (cancelled) return JobTerminalState.CANCELLED
        if (sessionError != null) return JobTerminalState.ERROR
        if (list.any { isOpen(it.state) }) {
            // ASW7A2 §2.4 — aberto com Parar pedido = PARTIAL com os trechos
            // marcados e conclusão devida (T1); sem Parar pedido, é erro.
            // INT-2B §2.1 — o Parar pode estar pendente no controlador antes
            // de o orquestrador marcar a trilha (decode em voo além do T1):
            // continua "em conclusão", nunca erro.
            return if (stopRequested || stopPending) JobTerminalState.PARTIAL else JobTerminalState.ERROR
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

    /**
     * ASW7A2 §2.4 — evento único `preview_final_completo`: só é devido quando
     * não há mais aberto (a conclusão terminou, foi interrompida ou não havia
     * nada a concluir). A primeira chamada devolve `true` e consome o direito;
     * as seguintes devolvem `false`.
     */
    fun takeFinalComplete(): Boolean {
        if (finalCompleteEmitted) return false
        if (list.any { isOpen(it.state) }) return false
        finalCompleteEmitted = true
        return true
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
     * provisório) — nunca uma prévia exportada como final. Com o Parar pedido
     * (em conclusão), os abertos saem marcados.
     */
    fun displayFinalText(): String {
        val out = StringBuilder()
        for (b in list) {
            when {
                b.state == PreviewBlockState.PENDING || b.state == PreviewBlockState.IN_FLIGHT -> {
                    if (stopRequested || b.decodedUntilSample > b.wsSample) {
                        appendPiece(out, pieceFor(b))
                    } else {
                        break
                    }
                }
                else -> appendPiece(out, pieceFor(b))
            }
        }
        return out.toString()
    }

    private fun pieceFor(b: PreviewBlockRecord): String = when (b.state) {
        PreviewBlockState.SUCCESS, PreviewBlockState.NO_SPEECH -> b.text
        PreviewBlockState.PARTIAL, PreviewBlockState.FAILED, PreviewBlockState.CANCELLED,
        PreviewBlockState.CONCLUDING, PreviewBlockState.PENDING, PreviewBlockState.IN_FLIGHT -> {
            val from = if (b.done) b.wsSample else maxOf(b.wsSample, b.decodedUntilSample)
            val m = marker(from, b.weSample)
            if (b.text.isBlank()) m else "${b.text} $m"
        }
    }

    private fun appendPiece(out: StringBuilder, piece: String) {
        if (piece.isBlank()) return
        if (out.isNotEmpty()) out.append(' ')
        out.append(piece)
    }

    /** Texto final exato (sem marcadores), usado na comparação byte a byte. */
    fun finalTextWithoutMarkers(): String =
        list.joinToString(" ") { it.text.trim() }.trim().replace(Regex("\\s+"), " ")

    private fun isOpen(state: PreviewBlockState): Boolean =
        state == PreviewBlockState.PENDING || state == PreviewBlockState.IN_FLIGHT ||
            state == PreviewBlockState.CONCLUDING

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
enum class PreviewBlockState { PENDING, IN_FLIGHT, SUCCESS, NO_SPEECH, PARTIAL, FAILED, CANCELLED, CONCLUDING }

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
    /** Fim já decodificado (fatias/turnos da ASW7A2 §2.3); nasce em `wsSample`. */
    val decodedUntilSample: Long = wsSample,
    /** Bloco fatia do Parar marcado (`CONCLUDING`) que a conclusão decodifica. */
    val deferred: Boolean = false,
    /** Fim do turno em voo (0 fora de voo). */
    val inFlightEndSample: Long = 0L,
    /** A única retentativa de I/O já foi usada. */
    val ioRetried: Boolean = false,
    /** INT-6C §2 — a retentativa única por decodificação vazia/falha sem fala já foi usada. */
    val speechRetried: Boolean = false,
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
    /** INT-2B §2.7 — a falha veio da rota NPU e não pode virar CPU em silêncio. */
    val origemHtp: Boolean = false,
    /** Trecho refeito na CPU por limite do modelo (motivo, sem texto). */
    val replay: String? = null,
)

/** Classificação do desfecho de um bloco; `IO_FAILED` é o único retentável. */
enum class PreviewBlockDecodeKind { SUCCESS, NO_SPEECH, IO_FAILED, FAILED, CANCELLED }
