package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAgenda
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockClose
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFinalTrack
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSegmenter
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockStopPolicy
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockWindow
import br.gov.sp.pcsp.launcher.livestream.PreviewStopPlan
import java.io.Closeable
import java.io.File

/**
 * ASW7A §2.2-§2.7 — sessão PURE do modo "ao vivo como prévia": liga o
 * [PreviewBlockSegmenter] (C20-X0) à [PreviewBlockFinalTrack], à [PreviewBlockAgenda]
 * (motor único) e ao [WhisperSessionAudio] (WAV incremental da sessão).
 *
 * A captura entrega PCM16LE par a [onCapturePcm] (thread do leitor); o worker da
 * sessão consome blocos com [nextPending]/[completeDecode] e NUNCA pede prévia
 * enquanto houver bloco pendente (o chamador consulta [pendingCount] antes de
 * agendar a passada de prévia — a passada é pulada, não enfileirada).
 *
 * No Parar, [onStop] fecha o bloco aberto em `finalAudioEnd` com a regra
 * pré-registrada de orçamento (2,5 s de estimativa; corte no quadro de menor
 * energia; cauda que não cabe vira `PARTIAL` marcada). No EOF, [onEof] fecha o
 * bloco aberto sem pad e sem divisão. O terminal é o da trilha final; a prévia
 * não entra aqui e não pode ser exportada.
 */
class PreviewBlockSession(
    cacheDir: File,
    sessionId: String,
    nowMs: () -> Long = { System.currentTimeMillis() },
    private val tailPadSamples: Long = 300L * 16L,
) : Closeable {

    private val lock = Any()
    val segmenter: PreviewBlockSegmenter = PreviewBlockSegmenter()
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
        val closed = segmenter.feed(bytes, 0, length)
        for (b in closed) track.addClosed(b)
        true
    }

    /** Amostras já entregues ao segmentador pelo chamador da captura. */
    fun samplesConsumed(): Long = synchronized(lock) { segmenter.samplesConsumed }

    /** Fim lógico do último bloco da trilha final. */
    fun effectiveEnd(): Long = synchronized(lock) { track.endSampleLogical }

    /** Blocos fechados e ainda pendentes de decode. */
    fun pendingCount(): Int = synchronized(lock) { track.pendingCount() }

    /** Pega o primeiro bloco pendente e o marca em voo (o chamador decodifica UMA vez). */
    fun nextPending(): PreviewBlockRecord? = synchronized(lock) {
        if (stopped && track.pendingCount() == 0) return@synchronized null
        val first = track.blocks.firstOrNull { it.state == br.gov.sp.pcsp.launcher.livestream.PreviewBlockState.PENDING }
            ?: return@synchronized null
        track.beginDecode(first.index)
    }

    /** Aplica o decode do bloco em voo (retentativa de I/O fica a critério da trilha). */
    fun completeDecode(index: Int, decode: PreviewBlockDecode): PreviewBlockRecord = synchronized(lock) {
        track.completeDecode(index, decode)
    }

    /**
     * Parar: fecha o bloco aberto em `finalEndSample` com a regra do orçamento.
     * [inFlightRemainingMs] é a estimativa restante do bloco em voo (0 se não há).
     * Devolve o plano da divisão (ou `null` se não havia bloco aberto).
     */
    fun onStop(finalEndSample: Long, inFlightRemainingMs: Double): PreviewStopPlan? = synchronized(lock) {
        if (stopped) return@synchronized lastStopPlan
        stopped = true
        val closed = segmenter.finish(finalEndSample, PreviewBlockClose.STOP)
        val open = closed.lastOrNull { it.weSample == finalEndSample && it.wsSample < it.weSample }
        if (open == null) {
            lastStopPlan = null
            return@synchronized null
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
        for (p in plan.parts) {
            val ends = p.weSample == plan.openWeSample
            val close = if (ends) PreviewBlockClose.STOP else PreviewBlockClose.SPLIT
            val w = PreviewBlockWindow(track.blocks.size, p.wsSample, p.weSample, close)
            if (p.decode) {
                track.addClosed(w)
            } else {
                track.addUnprocessed(w, "PARCIAL: orçamento do Parar (2,5 s) esgotado")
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

    fun terminal(endSample: Long): JobTerminalState = synchronized(lock) { track.terminal(endSample) }
    fun exportText(endSample: Long): String = synchronized(lock) { track.exportText(endSample) }

    override fun close() {
        synchronized(lock) {
            stopped = true
            runCatching { audio.close() }
        }
    }
}
