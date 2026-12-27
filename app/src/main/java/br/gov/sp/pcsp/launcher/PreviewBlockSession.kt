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
import java.util.concurrent.PriorityBlockingQueue

/**
 * ASW7A §2.2-§2.7 + ASW7A2 §2.1/§2.3/§2.4 + ASW7E §2.1 + ASW7E3 §2.1/§2.2 +
 * ASW7E4 §2.1 — sessão PURE do modo "Streaming emulado": liga o
 * [PreviewBlockSegmenter] à [PreviewBlockFinalTrack], à
 * [PreviewBlockAgenda] (motor único) e ao [WhisperSessionAudio] (WAV
 * incremental da sessão). A ASW7E3 acrescenta o início do bloco aberto
 * ([openBlockStartSample]) e o relógio/quadros de fala do segmentador para a
 * prévia do bloco aberto e para a medida da tela. A ASW7E4 acrescenta a trava
 * de fala do bloco aberto ([previewSpeechConfirmed]): a sonda Silero roda na
 * MESMA thread da porta, atrás dos blocos fechados, sobre os últimos 4 s do
 * bloco aberto, a cada 500 ms e só com quadro de energia novo; falha ou demora
 * de 1 s conta como fala e fica no recibo (`previewProbeInfos`,
 * `previewConfirmations`).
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
 * INT-6C §2: o bloco que o segmentador marcou como silêncio digital provável
 * (`hasSpeech=false`, todas as amostras de `[ws, we)` zeradas, inclusive as
 * sobras fora do último quadro completo) vira `NO_SPEECH` direto, sem motor e
 * sem entrar na porta do Silero. Qualquer áudio incerto continua indo à porta
 * (ou ao motor, sem porta ativa): energia não dá baixa definitiva em fala.
 * `NoSpeech` da porta é a única confirmação de silêncio sem decodificar;
 * ausência, erro, dados incompletos e timeout nunca valem `NoSpeech`.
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
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val tailPadSamples: Long = 300L * 16L,
    speechRule: PreviewBlockSpeechRule = PreviewBlockSpeechRule.ASW7A2_LEGACY,
    private val gate: PreviewBlockSpeechGate? = null,
    /**
     * INT-3A §2.1 — variante C: sem prévia do bloco aberto, a sonda Silero da
     * prévia não é agendada (não há para que confirmar fala; só a porta dos
     * blocos fechados roda). Default = comportamento anterior.
     */
    private val previewProbesEnabled: Boolean = true,
    /**
     * INT-4 §3 (variante D) — avisa que um bloco fechou e vai precisar de
     * decode; a prévia descartável em voo é interrompida no nativo.
     */
    private val onBlockClosed: (() -> Unit)? = null,
    /**
     * INT-6C §3 — telemetria opcional (no-op no produto; a variante de aceite
     * liga ao JSONL estrito): janela fechada pelo segmentador e início/fim da
     * porta Silero, com tempos monotônicos no envelope do log.
     */
    private val onBlockWindow: (PreviewBlockWindow) -> Unit = {},
    private val onGateEvent: (kind: String, ws: Long, we: Long, outcome: String, elapsedS: Double) -> Unit =
        { _, _, _, _, _ -> },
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

    /**
     * ASW7E4 §2.1 — tarefa da thread da porta. A ordem é a prioridade:
     * cauda do Parar (0) < bloco fechado (1) < sonda da prévia (2); o
     * encerramento ([Stop]) vem antes de tudo. A sonda NUNCA passa na frente de
     * um bloco fechado, mesmo que já esteja na fila.
     */
    private sealed class GateTask {
        abstract val order: Int
        abstract val seq: Long

        class Block(
            val key: GateKey,
            val priority: Boolean,
            override val seq: Long,
        ) : GateTask() {
            override val order: Int get() = if (priority) 0 else 1
        }

        class Probe(
            val probeSeq: Long,
            val blockStart: Long,
            val ws: Long,
            val we: Long,
            override val seq: Long,
        ) : GateTask() {
            override val order: Int get() = 2
        }

        class Stop(override val seq: Long) : GateTask() {
            override val order: Int get() = -1
        }
    }

    private class OpenPreviewState(val blockStart: Long) {
        var confirmedAtMs: Long? = null
        var confirmedHow: String? = null
        var probePending: Boolean = false
        var pendingProbeSeq: Long = -1L
        var pendingRequestedAtMs: Long = -1L
        var lastProbeRequestMs: Long = -1L
        var lastProbeEnergyFrames: Long = -1L
        var probesRequested: Int = 0
    }

    private class PreviewProbeRecord(
        val seq: Long,
        val blockStart: Long,
        val ws: Long,
        val we: Long,
        val requestedAtMs: Long,
    ) {
        var outcome: String? = null
        var elapsedS: Double? = null
        var reason: String? = null
        var completedAtMs: Long? = null
        var timeoutMs: Long? = null
        var timeoutAtMs: Long? = null
    }

    // ASW7E2 §3.1 — fila de tarefas (blocos e sondas) com prioridade; sentinela
    // de encerramento sem wait/notify manual nem interrupt na thread da porta.
    private val gateQueue = PriorityBlockingQueue<GateTask>(
        11,
        Comparator { a, b ->
            val order = a.order.compareTo(b.order)
            if (order != 0) order else a.seq.compareTo(b.seq)
        },
    )
    private val gateQueued = HashSet<GateKey>()
    private val gateTasks = HashMap<GateKey, GateTask.Block>()
    private val gateResults = HashMap<GateKey, PreviewBlockGateEvaluation>()
    private val gateTimedOut = HashMap<GateKey, PreviewBlockGateOutcome.Failure>()
    private val blockGate = HashMap<Int, GateKey>()
    private val gateBlocks = HashMap<GateKey, MutableList<Int>>()
    private val gateFailures = ArrayList<PreviewDetectorFailure>()
    private val gateLog = ArrayList<PreviewBlockGateInfo>()
    private var gateThread: Thread? = null
    private var gateInFlight: GateKey? = null
    private var gateTaskSeq = 0L
    @Volatile private var gateClosed = false
    private var closed = false

    // ASW7E4 §2.1 — trava da prévia do bloco aberto e sonda Silero.
    private val sessionStartMs: Long = nowMs()
    private var openPreview: OpenPreviewState? = null
    private var previewProbeSeq = 0L
    private val previewProbes = ArrayList<PreviewProbeRecord>()
    private val previewConfirmations = ArrayList<PreviewBlockConfirmation>()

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
     * ASW7E4 §2.1 — a trava de fala da prévia só existe na regra efetiva e com
     * a porta Silero ativa. O modo desmarcado/`ASW7A2_LEGACY` não muda.
     */
    fun previewGateActive(): Boolean = gateActive

    /**
     * ASW7E4 §2.1 — a prévia do bloco aberto pode rodar? Com a porta ativa, só
     * depois de O Silero confirmar fala NAQUELE bloco (ou da falha/demora da
     * sonda, que conta como fala). A trava fica aberta até o bloco fechar e o
     * bloco seguinte nasce travado. Sem porta ativa, devolve `true` (o motor
     * mantém a regra anterior de energia).
     */
    fun previewSpeechConfirmed(openStart: Long): Boolean = synchronized(lock) {
        if (!gateActive) return@synchronized true
        if (stopped || eof || closed) return@synchronized false
        // Um bloco que fechou entre a leitura do chamador e esta chamada não
        // pode mais ganhar passada com o início antigo.
        if (track.endSampleLogical != openStart) return@synchronized false
        val state = currentOpenPreviewLocked(openStart)
        if (state.confirmedAtMs != null) return@synchronized true
        val relNow = (nowMs() - sessionStartMs).coerceAtLeast(0L)
        if (state.probePending && state.pendingRequestedAtMs >= 0L &&
            relNow - state.pendingRequestedAtMs >= PREVIEW_PROBE_TIMEOUT_MS
        ) {
            markPreviewProbeTimeoutLocked(state)
            return@synchronized true
        }
        false
    }

    /**
     * ASW7E4 §2.1 — sondas da prévia do bloco aberto (uma entrada por pedido,
     * com tempo, resultado e eventual timeout) para o recibo.
     */
    fun previewProbeInfos(): List<PreviewProbeInfo> = synchronized(lock) {
        previewProbes.map { p ->
            PreviewProbeInfo(
                probe = p.seq,
                blockStartSample = p.blockStart,
                wsSample = p.ws,
                weSample = p.we,
                requestedAtMs = p.requestedAtMs,
                completedAtMs = p.completedAtMs,
                elapsedS = p.elapsedS,
                outcome = p.outcome,
                reason = p.reason,
                timeoutMs = p.timeoutMs,
                timeoutAtMs = p.timeoutAtMs,
            )
        }
    }

    /** ASW7E4 §2.1 — instante/motivo da confirmação de fala por bloco aberto. */
    fun previewConfirmations(): List<PreviewBlockConfirmation> = synchronized(lock) {
        previewConfirmations.toList()
    }

    /**
     * Consome PCM da captura: grava o áudio da sessão (incremental), alimenta o
     * segmentador e enfileira os blocos fechados por pausa/teto. A porta de
     * fala roda em thread própria; a captura nunca a executa. Devolve `false`
     * se a sessão já foi fechada/cancelada (o PCM é ignorado).
     */
    fun onCapturePcm(bytes: ByteArray, length: Int = bytes.size): Boolean {
        var closedNeedingWork = false
        val accepted = synchronized(lock) {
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
                onBlockWindow(b)
                val rec = track.addClosed(b)
                // INT-6B §2 — bloco que o segmentador já marcou sem fala vira
                // NO_SPEECH sem chamar o motor nem a porta do Silero.
                if (b.hasSpeech) registerGateForBlock(rec.index, b.wsSample, b.weSample)
            }
            // Só um bloco com fala vai ao motor; bloco sem fala fecha NO_SPEECH
            // direto e não justifica interromper a prévia.
            closedNeedingWork = closed.any { it.hasSpeech }
            // ASW7E4 §2.1 — a sonda do bloco aberto nasce da captura (não segura a
            // prévia nem o Parar); a thread da porta avalia depois dos blocos.
            schedulePreviewProbeLocked()
            true
        }
        // INT-4 §3 (D) — fora do lock da sessão: a prévia em voo, se houver, é
        // interrompida no nativo para o bloco fechado não esperar por ela.
        if (accepted && closedNeedingWork) runCatching { onBlockClosed?.invoke() }
        return accepted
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

    /**
     * INT-6D §2 — espera da porta ANTES do motor no Parar, com o limite que já
     * existe, mas SEM transformar tempo esgotado em veredito de falha: a
     * avaliação da porta continua na thread da porta e o chamador decodifica
     * uma vez. `NoSpeech` confirmado dentro do limite continua sem decodificar.
     * `null` = ainda sem veredito (tempo esgotado, sem porta ativa, cancelado
     * ou saiu da tela); um veredito de falha já registrado é devolvido.
     */
    fun awaitGateOutcomeBeforeMotor(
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
            if (gateClosed) return@synchronized null
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) return@synchronized null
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

    /**
     * INT-6D §2 — nova consulta à porta para ESTE bloco, depois de uma
     * falha/timeout e com o motor parado. Descarta o veredito provisório de
     * falha e reenfileira o bloco (prioridade da cauda); se a avaliação ainda
     * estiver em voo, apenas a aguarda. `NoSpeech` confirmado resolve o bloco
     * sem retentativa; `Speech`/nova falha seguem a regra da INT-6C.
     * `null` quando não há porta ativa ou quando cancelado/saiu da tela.
     */
    fun recheckGateOutcome(
        index: Int,
        timeoutMs: Long = STOP_GATE_TIMEOUT_MS,
        abort: () -> Boolean = { false },
    ): PreviewBlockGateOutcome? = synchronized(lock) {
        if (!gateActive) return@synchronized null
        val key = blockGate[index] ?: return@synchronized null
        val decidido = gateResults[key]?.outcome
        if (decidido is PreviewBlockGateOutcome.Speech || decidido is PreviewBlockGateOutcome.NoSpeech) {
            return@synchronized decidido
        }
        gateTimedOut.remove(key)
        gateResults.remove(key)
        if (closed || gateClosed) {
            return@synchronized PreviewBlockGateOutcome.Failure("porta de fala encerrada")
        }
        synchronized(gateLock) {
            if (!gateClosed && gateInFlight != key) {
                val existing = gateTasks[key]
                when {
                    existing == null -> {
                        val task = GateTask.Block(key, true, ++gateTaskSeq)
                        gateTasks[key] = task
                        gateQueued.add(key)
                        gateQueue.offer(task)
                    }
                    !existing.priority -> {
                        gateQueue.remove(existing)
                        val task = GateTask.Block(key, true, ++gateTaskSeq)
                        gateTasks[key] = task
                        gateQueue.offer(task)
                    }
                }
            }
            ensureGateThreadLocked()
        }
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (true) {
            gateResults[key]?.let { evaluation ->
                val outcome = evaluation.outcome
                if (outcome is PreviewBlockGateOutcome.NoSpeech) {
                    for (i in gateBlocks[key].orEmpty()) track.markGateNoSpeech(i)
                }
                return@synchronized outcome
            }
            if (abort() || track.isCancelled) return@synchronized null
            if (gateClosed) {
                return@synchronized PreviewBlockGateOutcome.Failure("porta de fala encerrada")
            }
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) {
                val reason = "porta de fala: tempo esgotado (${timeoutMs.coerceAtLeast(0L)} ms, nova consulta)"
                markGateTimeoutLocked(key, timeoutMs, reason)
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
     * INT-6C §2 — devolve ao trabalho um bloco cuja decodificação voltou vazia
     * ou falhou sem `NoSpeech` confirmado pela porta, para UMA retentativa na
     * mesma rota. O track controla o flag único (`speechRetried`).
     */
    fun requeueUnconfirmedSpeech(index: Int): PreviewBlockRecord? = synchronized(lock) {
        track.requeueUnconfirmedSpeech(index)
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
        openPreview = null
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
            onBlockWindow(open)
            val rec = track.addClosed(open)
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
            // INT-6C §2 — a única dispensa sem porta é o silêncio digital
            // provável (todas as amostras zero, inclusive as sobras). O resto
            // das partes herda a porta do bloco aberto inteiro.
            val speech = if (rule == PreviewBlockSpeechRule.ASW7A2_LEGACY) {
                segmenter.hasSpeechIn(p.wsSample, p.weSample)
            } else {
                !segmenter.isProvablySilent(p.wsSample, p.weSample)
            }
            val w = PreviewBlockWindow(track.blocks.size, p.wsSample, p.weSample, close, hasSpeech = speech)
            onBlockWindow(w)
            val rec = if (!speech) {
                track.addClosed(w)
            } else if (p.decode) {
                track.addClosed(w)
            } else {
                track.addDeferred(w, "PARCIAL: orçamento do Parar (2,5 s) esgotado")
            }
            if (speech) registerGateForBlock(rec.index, openWs, openWe, openKey)
        }
    }

    /** EOF natural: fecha o bloco aberto sem pad e sem divisão. */
    fun onEof(endSample: Long): List<PreviewBlockWindow> = synchronized(lock) {
        if (eof) return@synchronized emptyList()
        eof = true
        openPreview = null
        val closed = segmenter.finish(endSample, PreviewBlockClose.EOF)
        for (b in closed) {
            onBlockWindow(b)
            val rec = track.addClosed(b)
            if (b.hasSpeech) registerGateForBlock(rec.index, b.wsSample, b.weSample)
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

    fun terminal(endSample: Long, stopPending: Boolean = false): JobTerminalState =
        synchronized(lock) { track.terminal(endSample, stopPending) }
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
                gateTasks.clear()
                gateTaskSeq += 1L
                gateQueue.offer(GateTask.Stop(gateTaskSeq))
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
            if (gateInFlight == key) {
                // Já está na thread da porta; o resultado será aplicado.
            } else {
                val existing = gateTasks[key]
                when {
                    existing == null -> {
                        val task = GateTask.Block(key, priority, ++gateTaskSeq)
                        gateTasks[key] = task
                        gateQueued.add(key)
                        gateQueue.offer(task)
                    }
                    priority && !existing.priority -> {
                        gateQueue.remove(existing)
                        val task = GateTask.Block(key, true, ++gateTaskSeq)
                        gateTasks[key] = task
                        gateQueue.offer(task)
                    }
                }
            }
            ensureGateThreadLocked()
        }
    }

    /** Cria a thread da porta se ainda não existe (chamado com `gateLock` tomado). */
    private fun ensureGateThreadLocked() {
        val current = gateThread
        if (current != null && current.isAlive) return
        gateThread = Thread({ gateLoop() }, "asw7e-block-gate").also {
            it.isDaemon = true
            it.start()
        }
    }

    /**
     * ASW7E4 §2.1 — decide se é hora de pedir a sonda Silero do bloco aberto.
     * Roda na captura, só enfileira (a thread da porta avalia depois dos blocos
     * fechados). Cadência de 500 ms, apenas com quadro de energia novo, janela
     * = últimos 4 s do bloco aberto, nunca antes do início do bloco.
     */
    private fun schedulePreviewProbeLocked() {
        if (!previewProbesEnabled) return
        if (!gateActive || closed || stopped || eof) return
        val openStart = track.endSampleLogical
        val state = currentOpenPreviewLocked(openStart)
        if (state.confirmedAtMs != null || state.probePending) return
        val we = segmenter.samplesConsumed
        if (we - openStart < PREVIEW_PROBE_FIRST_MS * 16L) return
        val energyFrames = segmenter.energyFramesProcessed
        if (energyFrames <= state.lastProbeEnergyFrames) return
        val relNow = (nowMs() - sessionStartMs).coerceAtLeast(0L)
        if (state.lastProbeRequestMs >= 0L && relNow - state.lastProbeRequestMs < PREVIEW_PROBE_STEP_MS) return
        val ws = maxOf(openStart, we - PREVIEW_PROBE_WINDOW_MS * 16L)
        if (we <= ws) return
        val seq = ++previewProbeSeq
        previewProbes.add(PreviewProbeRecord(seq, openStart, ws, we, relNow))
        state.probePending = true
        state.pendingProbeSeq = seq
        state.pendingRequestedAtMs = relNow
        state.lastProbeRequestMs = relNow
        state.lastProbeEnergyFrames = energyFrames
        state.probesRequested += 1
        synchronized(gateLock) {
            if (gateClosed) {
                state.probePending = false
                previewProbes.lastOrNull()?.let {
                    it.outcome = "Descartada"
                    it.reason = "porta encerrada"
                    it.completedAtMs = relNow
                }
                return
            }
            val task = GateTask.Probe(seq, openStart, ws, we, ++gateTaskSeq)
            gateQueue.offer(task)
            ensureGateThreadLocked()
        }
    }

    private fun currentOpenPreviewLocked(openStart: Long): OpenPreviewState {
        val current = openPreview
        if (current != null && current.blockStart == openStart) return current
        val fresh = OpenPreviewState(openStart)
        openPreview = fresh
        return fresh
    }

    private fun markPreviewProbeTimeoutLocked(state: OpenPreviewState) {
        val record = previewProbes.firstOrNull { it.seq == state.pendingProbeSeq }
        val at = (state.pendingRequestedAtMs.coerceAtLeast(0L) + PREVIEW_PROBE_TIMEOUT_MS)
        if (record != null && record.timeoutMs == null) {
            record.timeoutMs = PREVIEW_PROBE_TIMEOUT_MS
            record.timeoutAtMs = at
        }
        confirmPreviewLocked(
            state,
            at,
            "Timeout",
            "sonda: tempo esgotado (${PREVIEW_PROBE_TIMEOUT_MS} ms)",
        )
    }

    private fun confirmPreviewLocked(
        state: OpenPreviewState,
        atMs: Long,
        how: String,
        reason: String?,
    ) {
        if (state.confirmedAtMs != null) return
        state.confirmedAtMs = atMs
        state.confirmedHow = how
        previewConfirmations.add(
            PreviewBlockConfirmation(
                blockStartSample = state.blockStart,
                atMs = atMs,
                how = how,
                probes = state.probesRequested,
                reason = reason,
            ),
        )
        lock.notifyAll()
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
        onGateEvent("fim", key.ws, key.we, "Failure", timeoutMs.coerceAtLeast(0L) / 1000.0)
        lock.notifyAll()
    }

    private fun timeoutReason(timeoutMs: Long): String =
        "porta de fala: tempo esgotado (${timeoutMs.coerceAtLeast(0L)} ms)"

    private fun evaluateGate(key: GateKey): PreviewBlockGateEvaluation = evaluatePcm(key.ws, key.we)

    private fun evaluatePcm(ws: Long, we: Long): PreviewBlockGateEvaluation {
        val pcm = readSessionAudioPcm(ws, we, 0L)
        if (pcm == null) {
            return PreviewBlockGateEvaluation(
                PreviewBlockGateOutcome.Failure("PCM do bloco indisponível [$ws,$we)"),
                0.0,
            )
        }
        val esperado = ((we - ws) * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (we > segmenter.samplesConsumed || pcm.size != esperado) {
            // INT-6C §2 — dado incompleto nunca é NoSpeech: sem o trecho
            // inteiro a porta não pode dar baixa definitiva em fala.
            return PreviewBlockGateEvaluation(
                PreviewBlockGateOutcome.Failure(
                    "PCM do bloco incompleto [$ws,$we): ${pcm.size} B, esperado $esperado B",
                ),
                0.0,
            )
        }
        return try {
            gate!!.evaluate(pcm, ws, we)
        } catch (t: Throwable) {
            PreviewBlockGateEvaluation(
                PreviewBlockGateOutcome.Failure(
                    "porta de fala: ${t.javaClass.simpleName}: ${t.message ?: ""}".trim(),
                ),
                0.0,
            )
        }
    }

    private fun processBlockTask(task: GateTask.Block) {
        val key = task.key
        synchronized(gateLock) {
            gateQueued.remove(key)
            gateTasks.remove(key)
            gateInFlight = key
        }
        val skip = synchronized(lock) {
            gateTimedOut.containsKey(key) || gateResults.containsKey(key)
        }
        if (skip || gateClosed) {
            synchronized(gateLock) { if (gateInFlight == key) gateInFlight = null }
            synchronized(lock) { lock.notifyAll() }
            return
        }
        onGateEvent("inicio", key.ws, key.we, "", 0.0)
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
        val gateOutcomeName = when (evaluation.outcome) {
            is PreviewBlockGateOutcome.Speech -> "Speech"
            is PreviewBlockGateOutcome.NoSpeech -> "NoSpeech"
            is PreviewBlockGateOutcome.Failure -> "Failure"
        }
        onGateEvent("fim", key.ws, key.we, gateOutcomeName, evaluation.elapsedS)
        synchronized(lock) {
            synchronized(gateLock) { if (gateInFlight == key) gateInFlight = null }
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
            lock.notifyAll()
        }
    }

    private fun processProbeTask(task: GateTask.Probe) {
        val active = synchronized(lock) {
            !gateClosed && !stopped && !eof && track.endSampleLogical == task.blockStart
        }
        val evaluation = if (active) {
            onGateEvent("sonda_inicio", task.ws, task.we, "", 0.0)
            try {
                evaluatePcm(task.ws, task.we)
            } catch (t: Throwable) {
                PreviewBlockGateEvaluation(
                    PreviewBlockGateOutcome.Failure(
                        "sonda: ${t.javaClass.simpleName}: ${t.message ?: ""}".trim(),
                    ),
                    0.0,
                )
            }
        } else {
            null
        }
        if (evaluation != null) {
            val probeOutcomeName = when (evaluation.outcome) {
                is PreviewBlockGateOutcome.Speech -> "Speech"
                is PreviewBlockGateOutcome.NoSpeech -> "NoSpeech"
                is PreviewBlockGateOutcome.Failure -> "Failure"
            }
            onGateEvent("sonda_fim", task.ws, task.we, probeOutcomeName, evaluation.elapsedS)
        }
        synchronized(lock) {
            val relNow = (nowMs() - sessionStartMs).coerceAtLeast(0L)
            val record = previewProbes.firstOrNull { it.seq == task.probeSeq }
            if (evaluation == null) {
                record?.outcome = "Descartada"
                record?.reason = "bloco fechado/encerrado antes da sonda"
                record?.completedAtMs = relNow
                val state = openPreview
                if (state != null && state.blockStart == task.blockStart &&
                    state.pendingProbeSeq == task.probeSeq
                ) {
                    state.probePending = false
                }
            } else {
                val outcome = evaluation.outcome
                val reason = (outcome as? PreviewBlockGateOutcome.Failure)?.reason
                record?.outcome = when (outcome) {
                    is PreviewBlockGateOutcome.Speech -> "Speech"
                    is PreviewBlockGateOutcome.NoSpeech -> "NoSpeech"
                    is PreviewBlockGateOutcome.Failure -> "Failure"
                }
                record?.elapsedS = evaluation.elapsedS
                record?.reason = reason
                record?.completedAtMs = relNow
                val state = openPreview
                if (!gateClosed && state != null && state.blockStart == task.blockStart &&
                    state.pendingProbeSeq == task.probeSeq
                ) {
                    state.probePending = false
                    if (state.confirmedAtMs == null) {
                        when (outcome) {
                            is PreviewBlockGateOutcome.Speech ->
                                confirmPreviewLocked(state, relNow, "Speech", null)
                            is PreviewBlockGateOutcome.Failure ->
                                confirmPreviewLocked(
                                    state, relNow, "Failure",
                                    reason ?: "falha na sonda da prévia",
                                )
                            is PreviewBlockGateOutcome.NoSpeech -> {}
                        }
                    }
                }
            }
            lock.notifyAll()
        }
    }

    private fun gateLoop() {
        try {
            while (!gateClosed) {
                val task = try {
                    gateQueue.take()
                } catch (_: InterruptedException) {
                    if (gateClosed) return
                    continue
                }
                if (gateClosed) return
                when (task) {
                    is GateTask.Stop -> return
                    is GateTask.Block -> processBlockTask(task)
                    is GateTask.Probe -> processProbeTask(task)
                }
            }
        } catch (_: Throwable) {
            // ASW7E2 §3.1 — nenhuma exceção escapa da thread da porta; os
            // esperadores são acordados e as esperas têm limite próprio.
            synchronized(gateLock) { gateInFlight = null }
            synchronized(lock) { lock.notifyAll() }
        }
    }

    companion object {
        /** ASW7E2 §3.1 — teto de espera pela porta no Parar (T1). */
        const val STOP_GATE_TIMEOUT_MS: Long = 1_000L
        /** ASW7E2 §3.1 — teto de espera pela porta na conclusão (T2)/EOF. */
        const val CONCLUSION_GATE_TIMEOUT_MS: Long = 5_000L

        /** ASW7E4 §2.1 — janela da sonda no bloco aberto (últimos 4 s). */
        const val PREVIEW_PROBE_WINDOW_MS: Long = 4_000L
        /** ASW7E4 §2.1 — cadência da sonda (e só com quadro de energia novo). */
        const val PREVIEW_PROBE_STEP_MS: Long = 500L
        /** ASW7E4 §2.1 — primeira sonda: meio segundo de bloco aberto. */
        const val PREVIEW_PROBE_FIRST_MS: Long = 500L
        /** ASW7E4 §2.1 — falha ou demora da sonda conta como fala após 1 s. */
        const val PREVIEW_PROBE_TIMEOUT_MS: Long = 1_000L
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

/**
 * ASW7E4 §2.1 — confirmação da fala do bloco aberto pela sonda da prévia.
 * [atMs] é relativo ao início da sessão; `how` = `Speech`, `Failure` ou `Timeout`.
 */
data class PreviewBlockConfirmation(
    val blockStartSample: Long,
    val atMs: Long,
    val how: String,
    val probes: Int,
    val reason: String?,
)

/**
 * ASW7E4 §2.1 — sonda da prévia do bloco aberto: janela, pedido, tempo e
 * resultado. `timeoutMs`/`timeoutAtMs` registram a demora que valeu como fala
 * mesmo que o `filterVad` ainda não tenha voltado.
 */
data class PreviewProbeInfo(
    val probe: Long,
    val blockStartSample: Long,
    val wsSample: Long,
    val weSample: Long,
    val requestedAtMs: Long,
    val completedAtMs: Long?,
    val elapsedS: Double?,
    val outcome: String?,
    val reason: String?,
    val timeoutMs: Long?,
    val timeoutAtMs: Long?,
)
