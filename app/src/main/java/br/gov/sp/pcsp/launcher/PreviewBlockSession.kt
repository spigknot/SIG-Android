package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAgenda
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockClose
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFinalTrack
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSegmenter
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockStopPolicy
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockWindow
import br.gov.sp.pcsp.launcher.livestream.PreviewSileroVad
import br.gov.sp.pcsp.launcher.livestream.PreviewStopPlan
import java.io.Closeable
import java.io.File

/**
 * ASW7A §2.2-§2.7 + ASW7A2 §2.1/§2.3/§2.4 — sessão PURE do modo "ao vivo como
 * prévia": liga o [PreviewBlockSegmenter] (C20-X0 + porta de fala) à
 * [PreviewBlockFinalTrack], à [PreviewBlockAgenda] (motor único) e ao
 * [WhisperSessionAudio] (WAV incremental da sessão).
 *
 * A captura entrega PCM16LE par a [onCapturePcm] (thread do leitor); o worker da
 * sessão consome blocos com [nextPending]/[completeDecode] e NUNCA pede prévia
 * enquanto houver bloco pendente (o chamador consulta [pendingCount] antes de
 * agendar a passada de prévia — a passada é pulada, não enfileirada). A guarda
 * de atraso (ASW7A2 §2.3) alterna bloco e prévia via [PreviewBlockAgenda]/
 * `PreviewBlockLagGuard` e usa [nextPending] com limite de turno quando a rota
 * é forçada.
 *
 * No Parar, [onStop] fecha o bloco aberto em `finalAudioEnd` com a regra
 * pré-registrada de orçamento (2,5 s de estimativa; corte no quadro de menor
 * energia; cauda que não cabe vira `CONCLUDING` — decodificável na conclusão
 * depois do terminal, T2). Bloco aberto sem fala vira `NO_SPEECH` sem decode.
 * A cauda do plano do Parar é decodificada no T1 via [nextStopTailPending];
 * a fila anterior e as fatias `CONCLUDING` ficam para a conclusão via
 * [nextPending]. O EOF fecha o bloco aberto sem pad e sem divisão. O terminal
 * é o da trilha final; a prévia não entra aqui e não pode ser exportada.
 * ASW7D2 §3.2 — a regra pedida é a regra efetiva: **não existe fallback** para
 * o limiar relativo (a). Detector ausente ao iniciar ⇒ a admissão do modo
 * fica indisponível com motivo (`PreviewDetectorAvailability`) e a sessão usa
 * o ao vivo atual. ASW7D2 §3.1 — falha do Silero por quadro (NaN/exceção)
 * conta como fala e o trecho vai para o recibo (`detectorFailures`).
 */
class PreviewBlockSession(
    cacheDir: File,
    sessionId: String,
    nowMs: () -> Long = { System.currentTimeMillis() },
    private val tailPadSamples: Long = 300L * 16L,
    speechRule: PreviewBlockSpeechRule = PreviewBlockSpeechRule.ASW7A2_LEGACY,
    private val sileroVad: PreviewSileroVad? = null,
) : Closeable {

    private val lock = Any()

    /**
     * ASW7D2 §3.2 — a regra pedida é a regra efetiva (sem fallback para o
     * limiar relativo). Detector ausente é barrado na admissão do modo
     * (`PreviewDetectorAvailability`), não aqui.
     */
    val rule: PreviewBlockSpeechRule = speechRule

    val segmenter: PreviewBlockSegmenter = PreviewBlockSegmenter(
        minPauseSamples = if (rule == PreviewBlockSpeechRule.ASW7A2_LEGACY) {
            PreviewBlockSegmenter.MIN_PAUSE_MS * 16L
        } else {
            PreviewBlockSegmenter.MIN_PAUSE_MS_ASW7D * 16L
        },
        rule = rule,
        sileroProb = sileroVad?.let { vad -> { window: Long -> vad.probability(window) } },
        startGate = PreviewSpeechRuleSettings.usesStartGate(rule),
    )
    val track: PreviewBlockFinalTrack = PreviewBlockFinalTrack(tailPadSamples)
    val agenda: PreviewBlockAgenda = PreviewBlockAgenda(nowMs)
    val audio: WhisperSessionAudio = WhisperSessionAudio.open(cacheDir, sessionId)

    private var stopped = false
    private var eof = false
    private var audioError: String? = null
    private var lastStopPlan: PreviewStopPlan? = null

    val audioErrorOrNull: String? get() = synchronized(lock) { audioError }
    val stopPlan: PreviewStopPlan? get() = synchronized(lock) { lastStopPlan }

    /**
     * ASW7D2 §3.1 — falhas do detector para o recibo: trechos em que o Silero
     * por quadro devolveu `NaN`/exceção (ou o provider faltou). Cada trecho já
     * conta como fala e é decodificado; o recibo declara o trecho e o motivo.
     */
    fun detectorFailures(): List<PreviewDetectorFailure> = synchronized(lock) {
        val out = ArrayList<PreviewDetectorFailure>()
        if (PreviewSpeechRuleSettings.usesSilero(rule)) {
            for (range in segmenter.sileroFailureRanges()) {
                out.add(
                    PreviewDetectorFailure(
                        range.first,
                        range.last + 1L,
                        "Silero por quadro: probabilidade NaN ou falha do provider",
                    ),
                )
            }
        }
        out
    }

    /**
     * Consome PCM da captura: grava o áudio da sessão (incremental), alimenta o
     * segmentador e enfileira os blocos fechados por pausa/teto. Devolve `false`
     * se a sessão já foi fechada/cancelada (o PCM é ignorado).
     */
    fun onCapturePcm(bytes: ByteArray, length: Int = bytes.size): Boolean = synchronized(lock) {
        if (stopped || eof) return@synchronized false
        try {
            audio.writePcm16(bytes, length)
        } catch (t: Throwable) {
            // O áudio da sessão falha observável, mas a transcrição de blocos
            // segue com o MESMO PCM entregue ao segmentador.
            audioError = t.message ?: t.javaClass.simpleName
        }
        // ASW7D §2 — o Silero consome o MESMO PCM antes do segmentador; as
        // probabilidades ficam indexadas por janela de 32 ms.
        runCatching { sileroVad?.accept(bytes, 0, length) }
        val closed = segmenter.feed(bytes, 0, length)
        for (b in closed) track.addClosed(b)
        true
    }

    /** Amostras já entregues ao segmentador pelo chamador da captura. */
    fun samplesConsumed(): Long = synchronized(lock) { segmenter.samplesConsumed }

    /** Fim lógico do último bloco da trilha final. */
    fun effectiveEnd(): Long = synchronized(lock) { track.endSampleLogical }

    /** Blocos fechados e ainda pendentes de decode (fila normal). */
    fun pendingCount(): Int = synchronized(lock) { track.pendingCount() }

    /** Blocos abertos de qualquer tipo (fila + fatias da conclusão). */
    fun unresolvedCount(): Int = synchronized(lock) { track.unresolvedCount() }

    /**
     * Pega o primeiro bloco aberto (PENDING ou fatia CONCLUDING) e o marca em
     * voo (o chamador decodifica UMA vez). [maxTurnSamples] limita o turno
     * (ASW7A2 §2.3 — guarda de atraso); `Long.MAX_VALUE` = bloco inteiro.
     */
    fun nextPending(maxTurnSamples: Long = Long.MAX_VALUE): PreviewBlockRecord? = synchronized(lock) {
        val first = track.blocks.firstOrNull { it.state == PreviewBlockState.PENDING || it.state == PreviewBlockState.CONCLUDING }
            ?: return@synchronized null
        val remaining = first.weSample - first.decodedUntilSample
        if (maxTurnSamples >= remaining) {
            track.beginDecode(first.index)
        } else {
            track.beginDecodeUpTo(first.index, first.decodedUntilSample + maxTurnSamples)
        }
    }

    /**
     * ASW7A2 §2.4 — primeiro `PENDING` da cauda do plano do Parar (T1),
     * mesmo com fila anterior pendente (que fica para a conclusão).
     */
    fun nextStopTailPending(): PreviewBlockRecord? = synchronized(lock) {
        val first = track.firstStopTailPending() ?: return@synchronized null
        track.beginStopTailDecode(first.index)
    }

    /** Aplica o decode do bloco em voo (retentativa de I/O fica a critério da trilha). */
    fun completeDecode(index: Int, decode: PreviewBlockDecode): PreviewBlockRecord = synchronized(lock) {
        track.completeDecode(index, decode)
    }

    /**
     * PCM de um bloco/fatia para o decode: no T1/anterior ao fim vem do buffer
     * da sessão (chamador decide a fonte); na conclusão vem do WAV da sessão
     * via [readSessionAudioPcm].
     */
    fun readSessionAudioPcm(fromSample: Long, toSample: Long, padSamples: Long = 0L): ByteArray? = synchronized(lock) {
        val base = audio.readPcm16(fromSample, toSample) ?: return@synchronized null
        if (padSamples <= 0L) return@synchronized base
        val padBytes = (padSamples * 2L).toInt()
        base.copyOf(base.size + padBytes)
    }

    /**
     * Parar: fecha o bloco aberto em `finalEndSample` com a regra do orçamento.
     * [inFlightRemainingMs] é a estimativa restante do bloco em voo (0 se não há).
     * Devolve o plano da divisão (ou `null` se não havia bloco aberto).
     * Bloco aberto sem fala fecha `NO_SPEECH` sem plano de decode; as fatias
     * que não couberem no orçamento entram `CONCLUDING` (conclusão em T2).
     */
    fun onStop(finalEndSample: Long, inFlightRemainingMs: Double): PreviewStopPlan? = synchronized(lock) {
        if (stopped) return@synchronized lastStopPlan
        stopped = true
        track.markStopRequested()
        val closed = segmenter.finish(finalEndSample, PreviewBlockClose.STOP)
        val open = closed.lastOrNull { it.weSample == finalEndSample && it.wsSample < it.weSample }
        if (open == null) {
            lastStopPlan = null
            return@synchronized null
        }
        if (!open.hasSpeech) {
            val plan = PreviewStopPlan(
                openWsSample = open.wsSample,
                openWeSample = open.weSample,
                inFlightRemainingMs = inFlightRemainingMs.coerceAtLeast(0.0),
                wholeEstimateMs = 0.0,
                split = false,
                parts = emptyList(),
            )
            track.markStopTailStart(track.blocks.size)
            track.addClosed(open)
            lastStopPlan = plan
            return@synchronized plan
        }
        val plan = PreviewBlockStopPolicy.plan(
            openWsSample = open.wsSample,
            openWeSample = open.weSample,
            inFlightRemainingMs = inFlightRemainingMs,
            minEnergyCut = { ws, we, max -> segmenter.minEnergyCut(ws, we, max, minPrefixSamples = 0L) },
            padSamples = tailPadSamples,
            floorSamples = PreviewBlockSegmenter.FLOOR_MS * 16L,
        )
        addStopPlan(plan)
        lastStopPlan = plan
        plan
    }

    private fun addStopPlan(plan: PreviewStopPlan) {
        track.markStopTailStart(track.blocks.size)
        for (p in plan.parts) {
            val ends = p.weSample == plan.openWeSample
            val close = if (ends) PreviewBlockClose.STOP else PreviewBlockClose.SPLIT
            val w = PreviewBlockWindow(track.blocks.size, p.wsSample, p.weSample, close, hasSpeech = true)
            if (p.decode) {
                track.addClosed(w)
            } else {
                track.addDeferred(w, "PARCIAL: orçamento do Parar (2,5 s) esgotado")
            }
        }
    }

    /** EOF natural: fecha o bloco aberto sem pad e sem divisão. */
    fun onEof(endSample: Long): List<PreviewBlockWindow> = synchronized(lock) {
        if (eof) return@synchronized emptyList()
        eof = true
        val closed = segmenter.finish(endSample, PreviewBlockClose.EOF)
        for (b in closed) track.addClosed(b)
        closed
    }

    fun markCancelled() = synchronized(lock) { track.markSession(cancelled = true) }
    fun markError(reason: String) = synchronized(lock) { track.markSession(error = reason) }

    /** ASW7A2 §2.4 — interrompe a conclusão com terminal honesto (CANCELLED/ERROR). */
    fun abortConclusion(reason: String, cancelled: Boolean = true) =
        synchronized(lock) { track.abortConclusion(reason, cancelled) }

    /** `true` quando a conclusão (T2) ainda tem bloco aberto a decodificar. */
    fun conclusionPending(): Boolean = synchronized(lock) { track.conclusionPending() }

    fun terminal(endSample: Long): JobTerminalState = synchronized(lock) { track.terminal(endSample) }
    fun exportText(endSample: Long): String = synchronized(lock) { track.exportText(endSample) }

    override fun close() {
        synchronized(lock) {
            stopped = true
            runCatching { audio.close() }
            runCatching { sileroVad?.close() }
        }
    }
}
