package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockAgenda
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockClose
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecode
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockFinalTrack
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateEvaluation
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockGateOutcome
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSegmenter
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechGate
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockSpeechRule
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockStopPolicy
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockWindow
import br.gov.sp.pcsp.launcher.livestream.PreviewStopPlan
import java.io.Closeable
import java.io.File
import java.util.concurrent.LinkedBlockingDeque

/**
 * ASW7A §2.2-§2.7 + ASW7A2 §2.1/§2.3/§2.4 + ASW7E §2.1 + ASW7E3 §2.1/§2.2 —
 * sessão PURE do modo "Streaming emulado": liga o [PreviewBlockSegmenter] à
 * [PreviewBlockFinalTrack], à [PreviewBlockAgenda] (motor único) e ao
 * [WhisperSessionAudio] (WAV incremental da sessão). A ASW7E3 acrescenta o
 * início do bloco aberto ([openBlockStartSample]) e o relógio/quadros de fala
 * do segmentador para a prévia do bloco aberto e para a medida da tela.
 *
 * A captura entrega PCM16LE par a [onCapturePcm] (thread do leitor); o worker da
 * sessão consome blocos com [nextPending]/[completeDecode] e NUNCA pede prévia
 * enquanto houver bloco pronto para decodificar. A ASW7E acrescenta a **porta
 * de fala por bloco** ([gate], `WhisperNative.filterVad` modo 1 nível 1): cada
 * bloco fechado é enfileirado para uma thread própria de porta (fora da captura
 * e sem segurar a prévia); enquanto a porta não termina, o bloco não entra na
 * fila de decode ([readyPendingCount] continua 0) e a prévia pode rodar. Porta
 * `NoSpeech` marca o bloco `NO_SPEECH` sem decodificar; falha da porta conta
 * como fala e vai para o recibo. No Parar, a porta do último bloco roda em
 * paralelo com o decode da cauda ([awaitGateOutcome]) e o texto só entra se a
 * porta aprovar ou falhar.
 *
 * A regra pedida é a regra efetiva: **não existe fallback** para limiar
 * relativo. Detector ausente ao iniciar ⇒ a admissão do modo fica indisponível
 * com motivo (`PreviewDetectorAvailability`) e a sessão usa o ao vivo atual.
 * A regra [PreviewBlockSpeechRule.ASW7A2_LEGACY] (controle das 36 geometrias,
 * nunca selecionável no app) não usa a porta.
 */
class PreviewBlockSession(
    cacheDir: File,
    sessionId: String,
    nowMs: () -> Long = { System.currentTimeMillis() },
    private val tailPadSamples: Long = 300L * 16L,
    speechRule: PreviewBlockSpeechRule = PreviewBlockSpeechRule.ASW7A2_LEGACY,
    private val gate: PreviewBlockSpeechGate? = null,
) : Closeable {

    private val lock = java.lang.Object()
    private val gateLock = java.lang.Object()

    /** ASW7E §2.1 — a regra pedida é a regra efetiva (sem fallback). */
    val rule: PreviewBlockSpeechRule = speechRule

    val segmenter: PreviewBlockSegmenter = PreviewBlockSegmenter(
        minPauseSamples = if (rule == PreviewBlockSpeechRule.ASW7A2_LEGACY) {
            PreviewBlockSegmenter.MIN_PAUSE_MS * 16L
        } else {
            PreviewBlockSegmenter.MIN_PAUSE_MS_ASW7E * 16L
        },
        rule = rule,
    )
    val track: PreviewBlockFinalTrack = PreviewBlockFinalTrack(tailPadSamples)
    val agenda: PreviewBlockAgenda = PreviewBlockAgenda(
        nowMs,
        speechMs = { segmenter.speechMsConsumed },
    )
    val audio: WhisperSessionAudio = WhisperSessionAudio.open(cacheDir, sessionId)

    init {
        // ASW7E3 §2.2 — a tela nasce vazia; o primeiro texto já mede desde aqui.
        agenda.noteScreenStart()
    }

    /** Porta silenciosa só existe na regra efetiva e quando o chamador a fornece. */
    private val gateActive: Boolean =
        PreviewSpeechRuleSettings.usesBlockGate(rule) && gate != null

    private data class GateKey(val ws: Long, val we: Long)

    // ASW7E2 §3.1 — fila de bloqueio pronta (LinkedBlockingDeque) com sentinela
    // de encerramento; nada de wait/notify manual nem interrupt na thread da porta.
    private val gateQueue = LinkedBlockingDeque<GateKey>()
    private val gateQueued = HashSet<GateKey>()
    private val gateResults = HashMap<GateKey, PreviewBlockGateEvaluation>()
    private val gateTimedOut = HashMap<GateKey, PreviewBlockGateOutcome.Failure>()
    private val blockGate = HashMap<Int, GateKey>()
    private val gateBlocks = HashMap<GateKey, MutableList<Int>>()
    private val gateFailures = ArrayList<PreviewDetectorFailure>()
    private val gateLog = ArrayList<PreviewBlockGateInfo>()
    private var gateThread: Thread? = null
    @Volatile private var gateClosed = false
    private var closed = false

    private var stopped = false
    private var eof = false
    private var audioError: String? = null
    private var lastStopPlan: PreviewStopPlan? = null

    val audioErrorOrNull: String? get() = synchronized(lock) { audioError }
    val stopPlan: PreviewStopPlan? get() = synchronized(lock) { lastStopPlan }

    /**
     * ASW7E §2.1 — falhas da porta de fala para o recibo: cada bloco em que a
     * porta retornou erro real (não `NoSpeech`) conta como fala, é decodificado
     * e o trecho/motivo entra nos campos `detector_falhas*`.
     */
    fun detectorFailures(): List<PreviewDetectorFailure> = synchronized(lock) {
        gateFailures.toList()
    }

    /** ASW7E §2.1 — tempo/resultado da porta por bloco (recibo e bancada). */
    fun gateInfos(): List<PreviewBlockGateInfo> = synchronized(lock) { gateLog.toList() }

    /**
     * Consome PCM da captura: grava o áudio da sessão (incremental), alimenta o
     * segmentador e enfileira os blocos fechados por pausa/teto. A porta de
     * fala roda em thread própria; a captura nunca a executa. Devolve `false`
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
        for (b in closed) {
            val rec = track.addClosed(b)
            registerGateForBlock(rec.index, b.wsSample, b.weSample)
        }
        true
    }

    /** Amostras já entregues ao segmentador pelo chamador da captura. */
    fun samplesConsumed(): Long = synchronized(lock) { segmenter.samplesConsumed }

    /**
     * ASW7E3 §2.1 — início do bloco ABERTO: fim lógico do último bloco fechado
     * (o segmentador fecha e adiciona na trilha na mesma chamada de captura).
     */
    fun openBlockStartSample(): Long = synchronized(lock) { track.endSampleLogical }

    /**
     * ASW7E3 §2.1 — quadros de fala (20 ms) no trecho `[wsSample, weSample)`.
     * A prévia do bloco aberto usa isto para (a) não decodificar silêncio e
     * (b) reconhecer passada vazia COM fala no trecho como passada ruim.
     */
    fun speechFramesIn(wsSample: Long, weSample: Long): Int = synchronized(lock) {
        segmenter.speechFramesIn(wsSample, weSample)
    }

    /** ASW7E3 §2.2 — relógio de fala consumido pelo segmentador (ms). */
    fun speechMsConsumed(): Long = synchronized(lock) { segmenter.speechMsConsumed }

    /** Fim lógico do último bloco da trilha final. */
    fun effectiveEnd(): Long = synchronized(lock) { track.endSampleLogical }

    /** Blocos fechados e ainda pendentes de decode (fila normal). */
    fun pendingCount(): Int = synchronized(lock) { track.pendingCount() }

    /** Cópia segura dos blocos da trilha (testes/recibo). */
    fun blocksSnapshot(): List<PreviewBlockRecord> = synchronized(lock) { track.blocks.toList() }

    /**
     * ASW7E §2.1 — blocos PENDING cuja porta de fala já decidiu (ou não há
     * porta): só estes podem ir ao motor. Usado pelo worker para não segurar a
     * prévia enquanto a porta de um bloco novo está em andamento.
     */
    /**
     * ASW7E2 §3.1 — mesmo critério de [nextPending]: só conta o PRIMEIRO bloco
     * aberto (PENDING/CONCLUDING). Outro bloco pronto atrás dele não libera o
     * laço para tentar `nextPending` em vão.
     */
    fun readyPendingCount(): Int = synchronized(lock) {
        val first = firstOpenLocked() ?: return@synchronized 0
        if (gateReadyLocked(first.index)) 1 else 0
    }

    /** Blocos abertos de qualquer tipo (fila + fatias da conclusão). */
    fun unresolvedCount(): Int = synchronized(lock) { track.unresolvedCount() }

    /**
     * Pega o primeiro bloco aberto (PENDING ou fatia CONCLUDING) e o marca em
     * voo (o chamador decodifica UMA vez). [maxTurnSamples] limita o turno
     * (ASW7A2 §2.3 — guarda de atraso); `Long.MAX_VALUE` = bloco inteiro.
     * Com a porta ativa, [waitForGate] decide se o chamador espera a porta
     * (conclusão/EOF) ou se prefere `null` para rodar a prévia no intervalo.
     */
    fun nextPending(
        maxTurnSamples: Long = Long.MAX_VALUE,
        waitForGate: Boolean = false,
        waitTimeoutMs: Long = CONCLUSION_GATE_TIMEOUT_MS,
        timeoutReportMs: Long = waitTimeoutMs,
        abort: () -> Boolean = { false },
    ): PreviewBlockRecord? = synchronized(lock) {
        val deadlineNs = System.nanoTime() + waitTimeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            if (abort() || track.isCancelled) return@synchronized null
            val first = firstOpenLocked() ?: return@synchronized null
            if (gateReadyLocked(first.index)) {
                val remaining = first.weSample - first.decodedUntilSample
                if (maxTurnSamples >= remaining) {
                    track.beginDecode(first.index)
                } else {
                    track.beginDecodeUpTo(first.index, first.decodedUntilSample + maxTurnSamples)
                }
                return@synchronized first
            }
            if (!waitForGate) return@synchronized null
            val key = blockGate[first.index] ?: return@synchronized null
            if (gateClosed) {
                markGateTimeoutLocked(key, timeoutReportMs, "porta de fala encerrada")
                continue
            }
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) {
                markGateTimeoutLocked(key, timeoutReportMs, timeoutReason(timeoutReportMs))
                continue
            }
            val sliceMs = (remainingNs / 1_000_000L).coerceIn(1L, 50L)
            try {
                lock.wait(sliceMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@synchronized null
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    /**
     * ASW7A2 §2.4 — primeiro `PENDING` da cauda do plano do Parar (T1),
     * mesmo com fila anterior pendente (que fica para a conclusão). A ASW7E
     * devolve o bloco mesmo com a porta ainda em andamento: o decode da cauda
     * roda em paralelo com a porta e [awaitGateOutcome] decide o texto.
     */
    fun nextStopTailPending(): PreviewBlockRecord? = synchronized(lock) {
        val first = track.firstStopTailPending() ?: return@synchronized null
        track.beginStopTailDecode(first.index)
    }

    /**
     * ASW7E §2.1 + ASW7E2 §3.1 — resultado da porta para o bloco, com espera
     * LIMITADA (padrão 1 s no Parar). Vencido o limite, o bloco conta como fala,
     * a falha vai ao recibo e um resultado atrasado da porta não altera o texto
     * já aceito. `null` quando não há porta ativa (ou abortado por cancel/exit).
     */
    fun awaitGateOutcome(
        index: Int,
        timeoutMs: Long = STOP_GATE_TIMEOUT_MS,
        abort: () -> Boolean = { false },
    ): PreviewBlockGateOutcome? = synchronized(lock) {
        if (!gateActive) return@synchronized null
        val key = blockGate[index] ?: return@synchronized null
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            gateTimedOut[key]?.let { return@synchronized it }
            gateResults[key]?.let { return@synchronized it.outcome }
            if (abort() || track.isCancelled) return@synchronized null
            if (gateClosed) {
                markGateTimeoutLocked(key, timeoutMs, "porta de fala encerrada")
                return@synchronized gateTimedOut[key]
            }
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) {
                markGateTimeoutLocked(key, timeoutMs, timeoutReason(timeoutMs))
                return@synchronized gateTimedOut[key]
            }
            val sliceMs = (remainingNs / 1_000_000L).coerceIn(1L, 50L)
            try {
                lock.wait(sliceMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@synchronized null
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    /** ASW7E §2.1 — resultado já disponível da porta para o bloco (sem esperar). */
    fun gateOutcomeNow(index: Int): PreviewBlockGateOutcome? = synchronized(lock) {
        if (!gateActive) return@synchronized null
        val key = blockGate[index] ?: return@synchronized null
        gateTimedOut[key]?.let { return@synchronized it }
        gateResults[key]?.outcome
    }

    /** Aplica o decode do bloco em voo (retentativa de I/O fica a critério da trilha). */
    fun completeDecode(index: Int, decode: PreviewBlockDecode): PreviewBlockRecord = synchronized(lock) {
        track.completeDecode(index, decode)
    }

    /**
     * ASW7E §2.1 — bloqueia a conclusão de um bloco marcado `NO_SPEECH` pela
     * porta quando o decode já tinha sido iniciado em paralelo no Parar: o
     * texto decodificado é descartado e o bloco fica `NO_SPEECH`.
     */
    fun completeDecodeNoSpeech(index: Int, decode: PreviewBlockDecode): PreviewBlockRecord = synchronized(lock) {
        track.completeDecode(
            index,
            decode.copy(kind = br.gov.sp.pcsp.launcher.livestream.PreviewBlockDecodeKind.NO_SPEECH, text = ""),
        )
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
     * ASW7E §2.1 — o bloco aberto é enfileirado na porta antes do plano (a
     * porta decidirá `NO_SPEECH` sobre todas as fatias); as fatias mapeiam
     * para a mesma chave de porta do bloco aberto.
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
        val openKey = if (gateActive) GateKey(open.wsSample, open.weSample) else null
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
            val rec = track.addClosed(open)
            registerGateForBlock(rec.index, open.wsSample, open.weSample, openKey)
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
        addStopPlan(plan, open.wsSample, open.weSample, openKey)
        lastStopPlan = plan
        plan
    }

    private fun addStopPlan(plan: PreviewStopPlan, openWs: Long, openWe: Long, openKey: GateKey?) {
        track.markStopTailStart(track.blocks.size)
        for (p in plan.parts) {
            val ends = p.weSample == plan.openWeSample
            val close = if (ends) PreviewBlockClose.STOP else PreviewBlockClose.SPLIT
            val w = PreviewBlockWindow(track.blocks.size, p.wsSample, p.weSample, close, hasSpeech = true)
            val rec = if (p.decode) {
                track.addClosed(w)
            } else {
                track.addDeferred(w, "PARCIAL: orçamento do Parar (2,5 s) esgotado")
            }
            registerGateForBlock(rec.index, openWs, openWe, openKey)
        }
    }

    /** EOF natural: fecha o bloco aberto sem pad e sem divisão. */
    fun onEof(endSample: Long): List<PreviewBlockWindow> = synchronized(lock) {
        if (eof) return@synchronized emptyList()
        eof = true
        val closed = segmenter.finish(endSample, PreviewBlockClose.EOF)
        for (b in closed) {
            val rec = track.addClosed(b)
            registerGateForBlock(rec.index, b.wsSample, b.weSample)
        }
        closed
    }

    fun markCancelled() = synchronized(lock) {
        track.markSession(cancelled = true)
        lock.notifyAll()
    }
    fun markError(reason: String) = synchronized(lock) {
        track.markSession(error = reason)
        lock.notifyAll()
    }

    /** ASW7A2 §2.4 — interrompe a conclusão com terminal honesto (CANCELLED/ERROR). */
    fun abortConclusion(reason: String, cancelled: Boolean = true) =
        synchronized(lock) {
            track.abortConclusion(reason, cancelled)
            lock.notifyAll()
        }

    /** `true` quando a conclusão (T2) ainda tem bloco aberto a decodificar. */
    fun conclusionPending(): Boolean = synchronized(lock) { track.conclusionPending() }

    fun terminal(endSample: Long): JobTerminalState = synchronized(lock) { track.terminal(endSample) }
    fun exportText(endSample: Long): String = synchronized(lock) { track.exportText(endSample) }

    /**
     * ASW7E2 §3.1 — fecha a sessão de forma idempotente e em qualquer momento:
     * a fila acorda por sentinela, sem `interrupt()` na thread da porta; nenhuma
     * exceção sai da thread e o áudio fecha uma única vez por sessão.
     */
    override fun close() {
        val firstClose = synchronized(lock) {
            if (closed) return@synchronized false
            closed = true
            stopped = true
            true
        }
        if (firstClose) {
            agenda.finishScreen()
            synchronized(gateLock) {
                gateClosed = true
                gateQueue.clear()
                gateQueued.clear()
                gateQueue.offerFirst(GATE_STOP)
            }
            synchronized(lock) { lock.notifyAll() }
        }
        runCatching { audio.close() }
    }

    // ---------------------------------------------------------------- porta

    private fun registerGateForBlock(index: Int, ws: Long, we: Long, preKey: GateKey? = null) {
        if (!gateActive) return
        val key = preKey ?: GateKey(ws, we)
        blockGate[index] = key
        gateBlocks.getOrPut(key) { ArrayList() }.add(index)
        // A porta pode já ter decidido este mesmo bloco (fatias do Parar ou
        // reavaliação); aplica o veredito sem perder a marcação NO_SPEECH.
        val decided = gateResults[key]
        if (decided != null) {
            if (decided.outcome is PreviewBlockGateOutcome.NoSpeech) track.markGateNoSpeech(index)
            return
        }
        if (gateTimedOut.containsKey(key)) return
        if (closed || gateClosed) {
            markGateTimeoutLocked(key, 0L, "porta de fala encerrada")
            return
        }
        synchronized(gateLock) {
            if (gateClosed) {
                markGateTimeoutLocked(key, 0L, "porta de fala encerrada")
                return
            }
            // `preKey` é o bloco aberto fechado pelo Parar: prioriza a porta dele
            // para o T1 não ficar atrás da fila de portas de blocos antigos.
            val priority = preKey != null
            if (!gateQueued.contains(key)) {
                if (priority) gateQueue.offerFirst(key) else gateQueue.offerLast(key)
                gateQueued.add(key)
            } else if (priority && gateQueue.firstOrNull() != key) {
                if (gateQueue.remove(key)) gateQueue.offerFirst(key)
            }
            if (gateThread == null) {
                gateThread = Thread({ gateLoop() }, "asw7e-block-gate").also {
                    it.isDaemon = true
                    it.start()
                }
            }
        }
    }

    private fun firstOpenLocked(): PreviewBlockRecord? =
        track.blocks.firstOrNull {
            it.state == PreviewBlockState.PENDING || it.state == PreviewBlockState.CONCLUDING
        }

    private fun gateReadyLocked(index: Int): Boolean {
        if (!gateActive) return true
        val key = blockGate[index] ?: return true
        return gateResults.containsKey(key) || gateTimedOut.containsKey(key)
    }

    /** Marca o timeout como fala + falha no recibo (chamado com `lock` tomado). */
    private fun markGateTimeoutLocked(key: GateKey, timeoutMs: Long, reason: String) {
        if (gateResults.containsKey(key) || gateTimedOut.containsKey(key)) return
        val failure = PreviewBlockGateOutcome.Failure(reason)
        gateTimedOut[key] = failure
        gateLog.add(
            PreviewBlockGateInfo(
                wsSample = key.ws,
                weSample = key.we,
                outcome = "Failure",
                elapsedS = timeoutMs.coerceAtLeast(0L) / 1000.0,
                reason = reason,
            ),
        )
        gateFailures.add(PreviewDetectorFailure(key.ws, key.we, reason))
        lock.notifyAll()
    }

    private fun timeoutReason(timeoutMs: Long): String =
        "porta de fala: tempo esgotado (${timeoutMs.coerceAtLeast(0L)} ms)"

    private fun evaluateGate(key: GateKey): PreviewBlockGateEvaluation {
        val pcm = readSessionAudioPcm(key.ws, key.we, 0L)
        if (pcm == null) {
            return PreviewBlockGateEvaluation(
                PreviewBlockGateOutcome.Failure("PCM do bloco indisponível [${key.ws},${key.we})"),
                0.0,
            )
        }
        return try {
            gate!!.evaluate(pcm, key.ws, key.we)
        } catch (t: Throwable) {
            PreviewBlockGateEvaluation(
                PreviewBlockGateOutcome.Failure(
                    "porta de fala: ${t.javaClass.simpleName}: ${t.message ?: ""}".trim(),
                ),
                0.0,
            )
        }
    }

    private fun gateLoop() {
        var current: GateKey? = null
        try {
            while (!gateClosed) {
                val key = try {
                    gateQueue.takeFirst()
                } catch (_: InterruptedException) {
                    if (gateClosed) return
                    continue
                }
                if (key == GATE_STOP) {
                    if (gateClosed) return
                    continue
                }
                if (gateClosed) return
                current = key
                val evaluation = try {
                    evaluateGate(key)
                } catch (t: Throwable) {
                    PreviewBlockGateEvaluation(
                        PreviewBlockGateOutcome.Failure(
                            "porta de fala: ${t.javaClass.simpleName}: ${t.message ?: ""}".trim(),
                        ),
                        0.0,
                    )
                }
                synchronized(lock) {
                    synchronized(gateLock) { gateQueued.remove(key) }
                    if (!gateClosed && !gateTimedOut.containsKey(key)) {
                        gateResults[key] = evaluation
                        val outcome = evaluation.outcome
                        val reason = (outcome as? PreviewBlockGateOutcome.Failure)?.reason
                        gateLog.add(
                            PreviewBlockGateInfo(
                                wsSample = key.ws,
                                weSample = key.we,
                                outcome = when (outcome) {
                                    is PreviewBlockGateOutcome.Speech -> "Speech"
                                    is PreviewBlockGateOutcome.NoSpeech -> "NoSpeech"
                                    is PreviewBlockGateOutcome.Failure -> "Failure"
                                },
                                elapsedS = evaluation.elapsedS,
                                reason = reason,
                            ),
                        )
                        if (outcome is PreviewBlockGateOutcome.Failure) {
                            gateFailures.add(
                                PreviewDetectorFailure(
                                    key.ws, key.we,
                                    reason ?: "falha na porta de fala (filterVad)",
                                ),
                            )
                        }
                        if (outcome is PreviewBlockGateOutcome.NoSpeech) {
                            for (index in gateBlocks[key].orEmpty()) track.markGateNoSpeech(index)
                        }
                    }
                    current = null
                    lock.notifyAll()
                }
            }
        } catch (_: Throwable) {
            // ASW7E2 §3.1 — nenhuma exceção escapa da thread da porta; se o
            // inesperado ocorrer, o bloco conta como fala e os esperadores são
            // acordados (a espera também tem limite próprio).
            val pending = current ?: return
            runCatching {
                synchronized(lock) {
                    synchronized(gateLock) { gateQueued.remove(pending) }
                    if (!gateClosed && !gateResults.containsKey(pending) && !gateTimedOut.containsKey(pending)) {
                        markGateTimeoutLocked(pending, 0L, "porta de fala: falha interna na thread")
                    }
                }
            }
        }
    }

    companion object {
        /** ASW7E2 §3.1 — teto de espera pela porta no Parar (T1). */
        const val STOP_GATE_TIMEOUT_MS: Long = 1_000L
        /** ASW7E2 §3.1 — teto de espera pela porta na conclusão (T2)/EOF. */
        const val CONCLUSION_GATE_TIMEOUT_MS: Long = 5_000L

        private val GATE_STOP = GateKey(Long.MIN_VALUE, Long.MIN_VALUE)
    }
}

/** ASW7E §2.1 — recibo de uma avaliação da porta de fala por bloco. */
data class PreviewBlockGateInfo(
    val wsSample: Long,
    val weSample: Long,
    /** `Speech`, `NoSpeech` ou `Failure`. */
    val outcome: String,
    val elapsedS: Double,
    val reason: String?,
)
