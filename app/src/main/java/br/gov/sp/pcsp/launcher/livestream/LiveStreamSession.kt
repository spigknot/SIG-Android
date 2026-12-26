package br.gov.sp.pcsp.launcher.livestream

import br.gov.sp.pcsp.launcher.JobTerminalState
import java.security.MessageDigest

/** ASW5I §2 — SHA-256 hex (minúsculo) de bytes; usado nos digests do recibo. */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * ASW5I §2 — digest canônico dos spans de evidência (VAD/silêncio absoluto):
 * `kind:start:end;...` em ordem, SHA-256 hex. Replay e produção usam a mesma
 * serialização para provar que a entrada foi idêntica.
 */
fun evidenceDigest(spans: List<Evidence>): String =
    sha256Hex(spans.joinToString(";") { "${it.kind}:${it.startSample}:${it.endSample}" }.toByteArray(Charsets.UTF_8))

/**
 * ASW4B — `LiveStreamSession`: o **dono da sessão ao vivo** quando a chave de
 * laboratório está ligada (ESPEC §2.1–§3.5).
 *
 * Este seam puro reúne, em uma máquina de estados sem Android e sem I/O:
 * - a captura no [LiveRollingAudioBuffer] (`writePcm16` + `capturedSamples`);
 * - a cadência e a janela pelo [LiveStreamingGovernor]/[LiveStreamAgenda];
 * - a alimentação do contrato pela ponte [LiveStreamBridge] com a evidência de
 *   áudio calculada do PCM (`liveVadEvidence`/`liveSilenceEvidenceAbs`);
 * - o `Parar` (trava `finalAudioEndSample`, regra dos 250 ms de passada em voo,
 *   passada `FINAL_STOP` com 300 ms de silêncio digital) e o `Cancelar`;
 * - o dreno de EOF em blocos de 12 s, último `FINAL_STOP`;
 * - o terminal tipado no fim (`SUCCESS`/`PARTIAL`/`NO_SPEECH`/`CANCELLED`/
 *   `ERROR`).
 *
 * O relógio é **injetado** ([LiveStreamClock]) e a leitura térmica também
 * (`thermal`): no aparelho são o relógio monotônico e [LiveThermalAndroid]; no
 * diferencial de PC são tempo virtual e um leitor roteirizado. A máquina é
 * determinística para a mesma entrada/relógio, o que permite comparar a
 * sequência de janelas (`ws`/`we`/motivo/instante) com o harness de referência.
 *
 * ## Quem usa
 * - Produção (`RemoteSttActivity` via `WhisperLiveSessions`), chave
 *   `live_stream_committer_enabled` **ligada**: esta sessão é o único dono do
 *   decode (não há sombra paralela). Desligada, o pipeline antigo
 *   ([LiveTextCommitter] + coordenador) segue intocado. A página antiga do
 *   Whisper (`WhisperActivity`), hoje só no laboratório (`src/whisperlab`),
 *   também usa esta sessão.
 * - Testes JVM e diferencial de ponta a ponta: o mesmo código com decodificador
 *   falso e relógio virtual.
 */
fun interface LiveStreamClock {
    fun nowMs(): Long
}

/** Agenda de janelas: a do produto (`Longo`/`Equilibrado`) ou uma agenda fixa de prova. */
enum class LiveStreamAgenda {
    /** Perfil do usuário + rota + térmica decididos pelo governador. */
    PROFILE,
    /** Autopaced do governador (G0): passo = clamp(1,25·Tdec, 1,0 s, 3,5 s). */
    G0,
    /** G1 fixo (1,25 s) — ASW3E. */
    G1,
    /** G2 fixo (1,75 s) — ASW3E. */
    G2,
    /** G3 fixo (2,50 s) — ASW3E. */
    G3,
}

/** Plano de uma passada emitido pela sessão. */
data class LivePassPlan(
    val passIndex: Int,
    val wsSample: Long,
    val weSample: Long,
    val reason: Reason,
    val decodeEndSample: Long,
    val decodeHadPad: Boolean,
    /** Silêncio digital acrescentado ao decode (amostras); 300 ms na passada final. */
    val padSamples: Long,
    val level: String,
    val scheduledMs: Long,
    /** Amostras capturadas no INSTANTE do agendamento (o harness da PC fecha o `captured` da iteração). */
    val capturedAtSchedule: Long = 0L,
    val catchUp: Boolean = false,
    val drain: Boolean = false,
    /** Evidência de VAD/silêncio absoluto da janela (coordenadas ABSOLUTAS). */
    val evidence: List<Evidence> = emptyList(),
    val evidenceAbs: List<Evidence> = emptyList(),
) {
    /** Milissegundos de pad (o recibo usa 300 ms; amostras / 16). */
    val padMs: Long get() = padSamples / 16L
}

/** Resultado de aplicar uma passada. `applied=false` = passada descartada no Parar. */
data class LivePassOutcome(
    val plan: LivePassPlan,
    val result: PassResult?,
    val applied: Boolean,
    val reusedInflight: Boolean = false,
    /**
     * ASW7E3 §2.1 — prévia do bloco aberto: `false` quando a passada foi rejeitada
     * (loop, truncada, vazia com fala no trecho ou falha do decodificador); a
     * hipótese anterior é mantida. No contrato ASW-LA2 o default preserva o
     * comportamento anterior (`applied`).
     */
    val previewAccepted: Boolean = true,
    /** ASW7E3 §2.1 — motivo da rejeição da prévia, ou `null` quando aceita. */
    val previewReason: String? = null,
    /** ASW7E3 §2.1 — hipótese vigente do bloco depois desta passada. */
    val previewHypothesis: String = "",
)

/** Uma linha do traço da sessão (mesmo conteúdo do `ReplayTrace` da referência). */
data class LiveStreamTrace(
    val seq: Int,
    val scheduledMs: Long,
    val completedMs: Long,
    val wsSample: Long,
    val weSample: Long,
    val reason: Reason,
    val decodeHadPad: Boolean,
    val padSamples: Long,
    val level: String,
    val result: PassResult,
    val committedCount: Int,
    val provisionalCount: Int,
    val committedText: String,
    val forcedText: String,
    val provisionalText: String,
    val pendingDiv: List<String>,
    val catchUp: Boolean,
    val drain: Boolean,
    /** ASW5B §2.7 — índice da passada (receita por passada). */
    val passIndex: Int = 0,
    /** ASW5B §2.7 — origem do decode (o contrato pode ter estendido até aqui). */
    val decodeEndSample: Long = 0L,
    /** ASW5B §2.7 — custo do decode desta passada (s). */
    val decodeS: Double = 0.0,
    /** ASW5B §2.7 — palavras cruas devolvidas pelo motor nesta janela. */
    val words: List<String> = emptyList(),
    /** ASW5B §2.7 — segmentos com tempo devolvidos pelo motor nesta janela (ms). */
    val segments: List<SegmentTime> = emptyList(),
    /** ASW5B §2.7 — cadência decidida para esta passada (perfil/efetivo/motivo/leitura). */
    val cadence: LiveCadenceReceiptLine? = null,
    /** ASW5B §2.7 — leitura térmica no instante da passada. */
    val thermalStatus: Int = 0,
    val headroom: Double? = null,
    val skinC: Double? = null,
    /** ASW5E §2.1 — fila separada da inferência (ms). */
    val queueMs: Long? = null,
    val inferMs: Long? = null,
    /** ASW5E §2.1 — contadores da rota HTP desta janela (delta por janela). */
    val voltasCpu: Int = 0,
    val passosCpu: Int = 0,
    val passosHtp: Int = 0,
    val motivoVoltaCpu: String? = null,
    val tokensGerados: Int = 0,
    val tokensPrompt: Int = 0,
    val decodersCpuCarregados: Boolean = false,
    /** ASW5F §2.2 — detector de loop abortou a janela (texto até a repetição). */
    val loopAbortado: Boolean = false,
    val loopMotivo: String? = null,
    val loopTokensDescartados: Int = 0,
    /** ASW5F §2.2 — estouro de cache (199) sem loop: volta à CPU contada à parte. */
    val voltasCpuLimiteSemLoop: Int = 0,
    /** ASW5F §2.2 — texto truncado (loop ou teto de tokens). */
    val truncado: Boolean = false,
    /** ASW5E §2.2 — PCM pedido/entregue/origem/alinhamento da janela. */
    val pcmRead: LivePcmWindowRead? = null,
    /** ASW5I §2 — digest SHA-256 da evidência VAD de pausa (spans). */
    val evidenceSha256: String? = null,
    /** ASW5I §2 — digest SHA-256 da evidência de silêncio absoluto (spans). */
    val evidenceAbsSha256: String? = null,
    /** ASW5I §2 — capturado no instante do agendamento (por que a cauda é do tamanho que é). */
    val capturedAtScheduleSample: Long = -1L,
    /** ASW5I §2 — início da agenda depois do passo desta passada (scheduler no recibo). */
    val schedWsAfterSample: Long = -1L,
) {
    val wsMs: Long get() = wsSample / 16L
    val weMs: Long get() = weSample / 16L

    /**
     * ASW5B §2.7 — linha do recibo por passada, para o arquivo do sandbox.
     *
     * Guarda o **texto bruto** do motor e o texto publicado pelas três classes,
     * mais janela, custo, cadência e leitura térmica. Sem ele, a sessão do
     * aparelho não pode ser repetida no PC (primeira prévia, avanço e churn
     * ficavam sem medida — ASW5 §1.7).
     */
    fun toJson(): org.json.JSONObject {
        val o = org.json.JSONObject()
        o.put("seq", seq)
        o.put("pass", passIndex)
        o.put("scheduled_ms", scheduledMs)
        o.put("completed_ms", completedMs)
        o.put("ws_ms", wsMs)
        o.put("we_ms", weMs)
        // ASW5H — coordenadas em AMOSTRAS (a ms truncada desloca ≤15 amostras
        // e muda a evidência/condições de borda no replay; o recibo antigo só
        // tinha ms). Aditivo: consumidores antigos ignoram.
        o.put("ws_sample", wsSample)
        o.put("we_sample", weSample)
        o.put("decode_end_sample", decodeEndSample)
        o.put("trim_sample", result.trim ?: org.json.JSONObject.NULL)
        o.put("decode_end_ms", decodeEndSample / 16L)
        o.put("reason", reason.name)
        o.put("level", level)
        o.put("decode_had_pad", decodeHadPad)
        o.put("pad_samples", padSamples)
        o.put("decode_s", decodeS)
        o.put("queue_ms", queueMs ?: org.json.JSONObject.NULL)
        o.put("infer_ms", inferMs ?: org.json.JSONObject.NULL)
        o.put("voltas_cpu", voltasCpu)
        o.put("passos_cpu", passosCpu)
        o.put("passos_htp", passosHtp)
        o.put("motivo_volta_cpu", motivoVoltaCpu ?: org.json.JSONObject.NULL)
        o.put("tokens_gerados", tokensGerados)
        o.put("tokens_prompt", tokensPrompt)
        o.put("decoders_cpu_carregados", decodersCpuCarregados)
        o.put("loop_abortado", loopAbortado)
        o.put("loop_motivo", loopMotivo ?: org.json.JSONObject.NULL)
        o.put("loop_tokens_descartados", loopTokensDescartados)
        o.put("voltas_cpu_limite_sem_loop", voltasCpuLimiteSemLoop)
        o.put("truncado", truncado)
        o.put("pcm_requested_bytes", pcmRead?.requestedBytes ?: org.json.JSONObject.NULL)
        o.put("pcm_delivered_bytes", pcmRead?.deliveredBytes ?: org.json.JSONObject.NULL)
        o.put("pcm_origin", pcmRead?.origin ?: org.json.JSONObject.NULL)
        o.put("pcm_alignment", pcmRead?.alignment ?: org.json.JSONObject.NULL)
        o.put("pcm_audio_completo", pcmRead?.audioCompleto ?: org.json.JSONObject.NULL)
        // ASW5I §2 — entrada exata do replay: digests do PCM entregue ao motor e
        // dos spans de evidência (VAD/silêncio absoluto), mais o captured da agenda.
        o.put("pcm_sha256", pcmRead?.bytes?.let { sha256Hex(it) } ?: org.json.JSONObject.NULL)
        o.put("evidence_sha256", evidenceSha256 ?: org.json.JSONObject.NULL)
        o.put("evidence_abs_sha256", evidenceAbsSha256 ?: org.json.JSONObject.NULL)
        o.put("captured_at_schedule_sample",
            if (capturedAtScheduleSample >= 0L) capturedAtScheduleSample else org.json.JSONObject.NULL)
        o.put("sched_ws_after_sample",
            if (schedWsAfterSample >= 0L) schedWsAfterSample else org.json.JSONObject.NULL)
        o.put("catch_up", catchUp)
        o.put("drain", drain)
        o.put("words_raw", org.json.JSONArray(words))
        val segs = org.json.JSONArray()
        for (s in segments) {
            val so = org.json.JSONObject()
            so.put("text", s.text)
            so.put("t0_ms", s.t0Ms)
            so.put("t1_ms", s.t1Ms)
            segs.put(so)
        }
        o.put("segments", segs)
        o.put("committed_text", committedText)
        o.put("forced_text", forcedText)
        o.put("provisional_text", provisionalText)
        o.put("committed_count", committedCount)
        o.put("provisional_count", provisionalCount)
        o.put("pending_div", org.json.JSONArray(pendingDiv))
        o.put("k_commit", result.kCommit)
        o.put("forced", result.forced)
        o.put("partial", result.partial)
        o.put("trim_ms", result.trim?.let { it / 16L } ?: org.json.JSONObject.NULL)
        o.put("thermal_status", thermalStatus)
        o.put("headroom", headroom ?: org.json.JSONObject.NULL)
        o.put("skin_c", skinC ?: org.json.JSONObject.NULL)
        val c = cadence
        if (c != null) {
            val co = org.json.JSONObject()
            co.put("profile", c.profile)
            co.put("step_ms", c.stepMs)
            co.put("adjusted_by", c.adjustedBy ?: org.json.JSONObject.NULL)
            co.put("reason", c.reason)
            co.put("thermal_status", c.thermalStatus)
            co.put("headroom", c.headroom ?: org.json.JSONObject.NULL)
            co.put("skin_c", c.skinC ?: org.json.JSONObject.NULL)
            o.put("cadence", co)
        } else {
            o.put("cadence", org.json.JSONObject.NULL)
        }
        return o
    }
}

/** Resultado do clique em Parar (regra dos 250 ms registrada no recibo). */
data class LiveStopResult(
    val atMs: Long,
    val finalAudioEndSample: Long,
    val plan: LiveStopClickPlan,
)

/**
 * A sessão do caminho novo. **Não é thread-safe por si**; o marco de produção
 * (Activity) serializa captura/agenda/decode com um lock curto (o decode em si
 * roda fora do lock). No diferencial, um único dreno virtual controla tudo.
 */
class LiveStreamSession(
    val generation: Int = 1,
    val profile: LiveCadenceProfile = LiveCadenceProfile.DEFAULT,
    val route: LiveRouteCost = LiveRouteCost(0L, "desconhecida"),
    val agenda: LiveStreamAgenda = LiveStreamAgenda.PROFILE,
    val level: String = "SEGMENT",
    val phaseMs: Long = 0L,
    /** Pad da passada final; 300 ms por desenho (C1/C2). */
    val tailPadMs: Long = Contract.STOP_TAIL_PAD_MS.toLong(),
    val buffer: LiveRollingAudioBuffer = LiveRollingAudioBuffer(),
    /** Estimativa inicial do custo de decode (s) para o governador autopaced. */
    initialTdecHatS: Double = 0.55,
    /**
     * ASW5K §2.5 — teto da janela de catch-up (ms). O produto usa 32 s
     * (comportamento ASW5I/ASW5J). A candidata de agenda do ASW5K mede 16 s no
     * MESMO replay contrafactual; o default só muda se o critério (WER e
     * duty estimado com custo R1 ≤ +5%) passar.
     */
    val catchUpMaxWindowMs: Long = 32_000L,
    /**
     * ASW5L §2/§3 — chave de variante de teste (default NONE = produto atual).
     * ASW5L_ASW5H/ASW5L_ASW5I reproduzem a agenda/final dessas rodadas;
     * ASW5L_BISECT_* parte da ASW5I e reverte UMA hunk; ASW5L_B1/B2 sao as
     * candidatas de destino dos retidos no teto (so contrato).
     */
    val variant: Mutant = Mutant.NONE,
    /**
     * ASW5H §2 — intervalo mínimo entre leituras térmicas (segundos de relógio).
     * Default de produção = [LIVE_THERMAL_READ_MIN_INTERVAL_MS]; 0 reproduz o
     * mutante antigo (leitura a cada poll de ~50 ms → headroom NaN).
     */
    private val thermalReadIntervalMs: Long = LIVE_THERMAL_READ_MIN_INTERVAL_MS,
) {
    /** Relógio injetado (monotônico no aparelho; virtual no diferencial). */
    var clock: LiveStreamClock = LiveStreamClock { 0L }
        private set

    /** Leitura térmica injetada; o padrão é indisponível (nunca silencioso). */
    var thermal: () -> LiveThermalReading = { LiveThermalReading.unavailable() }
        private set

    private val tdecHatInitial: Double = initialTdecHatS

    /** Relógio/leitura injetados após a construção (evita callbacks a Activity cedo). */
    fun attach(clock: LiveStreamClock, thermal: () -> LiveThermalReading = { LiveThermalReading.unavailable() }) {
        this.clock = clock
        this.thermal = thermal
    }

    /** ASW5L §2/§3 — variante de codigo (agenda/final) e mutante do contrato. */
    private val asw5lH: Boolean get() = variant == Mutant.ASW5L_ASW5H
    private val asw5lI: Boolean get() = variant == Mutant.ASW5L_ASW5I ||
        variant == Mutant.ASW5L_BISECT_ADVANCE_2S || variant == Mutant.ASW5L_BISECT_REPEAT_SEP ||
        variant == Mutant.ASW5L_BISECT_CLAMP_32 || variant == Mutant.ASW5L_BISECT_SCHEDWS
    private val asw5lLegacyFinal: Boolean get() = asw5lH || asw5lI
    private val asw5lClampOn: Boolean get() = !asw5lH && variant != Mutant.ASW5L_BISECT_CLAMP_32
    private val asw5lRepeatHold: Boolean get() = asw5lH || variant == Mutant.ASW5L_BISECT_REPEAT_SEP
    private val asw5lSchedWsOld: Boolean get() = asw5lH || variant == Mutant.ASW5L_BISECT_SCHEDWS

    /**
     * ASW5M §2 — chave de teste da "repetição limitada com orçamento do Parar".
     * `NONE` e as variantes ASW5L ficam fora: nada aqui roda no default.
     */
    private val asw5mRule: Boolean get() = variant == Mutant.ASW5M_R0 ||
        variant == Mutant.ASW5M_R1_BUDGET || variant == Mutant.ASW5M_R1_NO_BUDGET ||
        variant == Mutant.ASW5M_R2_BUDGET || variant == Mutant.ASW5M_MUT_UNLIMITED_REPEAT ||
        variant == Mutant.ASW5M_MUT_BUDGET_IGNORED
    /** Orçamento do Parar ligado (o "sem orçamento" e os mutantes o desligam). */
    private val asw5mBudgetOn: Boolean get() =
        variant == Mutant.ASW5M_R1_BUDGET || variant == Mutant.ASW5M_R2_BUDGET
    /** R = repetições permitidas por geometria (0 = sem repetição). */
    private val asw5mRepeatR: Int
        get() = when (variant) {
            Mutant.ASW5M_R0 -> 0
            Mutant.ASW5M_R1_BUDGET, Mutant.ASW5M_R1_NO_BUDGET, Mutant.ASW5M_MUT_BUDGET_IGNORED -> 1
            Mutant.ASW5M_R2_BUDGET -> 2
            Mutant.ASW5M_MUT_UNLIMITED_REPEAT -> Int.MAX_VALUE
            else -> 0
        }
    private val asw5mUnlimited: Boolean get() = variant == Mutant.ASW5M_MUT_UNLIMITED_REPEAT
    /** Variante ASW5M com repetição (> R=0): liga a regra (a)(b) e desliga o clamp. */
    private val asw5mActive: Boolean get() = asw5mRule && asw5mRepeatR > 0
    /** Variante do contrato: H/I/bisect/ASW5M usam o contrato default (NONE). */
    private val contractMutant: Mutant
        get() = if (asw5lLegacyFinal || asw5mRule) Mutant.NONE else variant

    /**
     * ASW6A §5.1 — variante de teto 28 s (cabe em uma passada de encoder de
     * 30 s). O default permanece o de produção (32 s); a variante existe só
     * atrás de [Mutant.ASW6A_CEILING_28], porque o replay das 7 células ASW5I
     * mostrou regressão conclusiva no Equilibrado.
     */
    private val ceiling28Variant: Boolean get() = variant == Mutant.ASW6A_CEILING_28
    private val ceilingDeferMaxMs: Long get() = if (ceiling28Variant) 28_000L else 32_000L
    private val catchUpEffectiveMaxMs: Long get() =
        if (ceiling28Variant) minOf(catchUpMaxWindowMs, 28_000L)
        else minOf(32_000L, catchUpMaxWindowMs)
    private val finalEloBaseMs: Long get() = if (ceiling28Variant) 28_000L else 32_000L

    /** Ponte: única porta para o contrato (evidência e `PassInput` na mesma função). */
    val bridge = LiveStreamBridge(generation = generation, level = level, mutant = contractMutant)
    val committer: LiveStreamCommitter get() = bridge.committer
    val cadence: LiveCadenceLedger get() = bridge.cadence

    /** Traço das passadas aplicadas, em ordem de conclusão. */
    val traces: List<LiveStreamTrace> get() = traceList.toList()
    private val traceList = mutableListOf<LiveStreamTrace>()

    private var inFlight: LivePassPlan? = null
    private var firstTrigger: Boolean = true
    private var analysedEnd: Long = 0L
    private var schedWs: Long = 0L
    private var tdecHatS: Double = tdecHatInitial
    private var catchUp: Boolean = false
    private var passSeq: Int = 0
    private var traceSeq: Int = 0

    /** ASW5M §2.1(b) — decodes aplicados por geometria `(ws, we)` (limite R). */
    private val decodedByGeometry = HashMap<Pair<Long, Long>, Int>()

    /** ASW5M §2.1(b) — geometria que o hold do teto quer repetir (autoriza o guarda). */
    private var repeatTarget: Pair<Long, Long>? = null

    private var stopRequested: Boolean = false
    private var stopClickMs: Long = -1L
    private var finalAudioEndSample: Long = 0L
    private var stopResult: LiveStopResult? = null
    private var inflightReceipt: LiveInflightReceipt = LiveInflightReceipt.absent()
    private var finalPlan: LivePassPlan? = null
    private var finalApplied: Boolean = false
    /** ASW6A §5.4 — corte real do prefixo confirmado na passada final (recibo). */
    private var finalCommittedPrefixCut: Int = 0
    private var finalized: Boolean = false
    private var cancelled: Boolean = false

    /** ASW5B §2.1 — espera REAL da passada em voo desde o clique (ms). */
    private var inflightRealWaitMs: Long? = null

    /** ASW5B §2.1 — preempções cooperativas disparadas depois do orçamento. */
    private var preemptions: Int = 0
    /** INT-3 §2.2 — passadas presas interrompidas no nativo (fora do orçamento do clique). */
    private var stallPreemptions: Int = 0

    private var draining: Boolean = false
    private var drainWs: Long = 0L
    private var drainInstantMs: Long = 0L
    private var drainPending: LivePassPlan? = null
    private var drainLast: Boolean = false

    private var decodeFailedSamples: Long = 0L
    private var decodeFailures: Int = 0
    private var sourceFailed: Boolean = false

    /** ASW5B §2.4 — amostras de janelas que falharam e NÃO puderam ser recobertas. */
    private var uncoveredSamples: Long = 0L

    /** ASW5B §2.4 — relatório de cada falha (tipo, fase, rota, janela, térmica). */
    private val failureList = mutableListOf<LiveDecodeFailure>()

    /** Tentativas falhas na MESMA origem de janela (`schedWs`); zera ao avançar. */
    private var failedAttemptsAtWs: Int = 0

    /** ASW5H §1 — geometria (`we`) da última falha em `schedWs`; a retentativa não a repete. */
    private var failedWeAtWs: Long = -1L

    /** ASW5B §2.4 — perda medida no fechamento (o recibo não pode subdeclarar). */
    private var finalLostSamples: Long = 0L

    /** Histórico de decisões de cadência do governador (perfil × rota × térmica). */
    private var lastDecision: LiveCadenceDecision? = null

    /** ASW5H §2 — cache da leitura térmica (≤ 1 leitura a cada 1,1 s). */
    private var thermalCached: LiveThermalReading? = null
    private var thermalCachedAtMs: Long = Long.MIN_VALUE

    // ------------------------- captura -------------------------

    /** PCM16LE; bytes ímpares são descartados (o leitor da Activity preserva o carry). */
    @Synchronized
    fun writePcm16(bytes: ByteArray): Long = buffer.writePcm16(bytes)

    /** Amostras absolutas já capturadas no buffer. */
    @Synchronized
    fun capturedSamples(): Long = buffer.ring.writePos / Pcm.BYTES_PER_SAMPLE

    /**
     * ASW7E3 §2.1 — passo atual do governador (perfil × rota × térmica) em ms,
     * para o motor de prévia do bloco aberto. O governador continua o mesmo;
     * este acessor só consulta a decisão (e a leitura térmica cacheada) sem
     * agendar passada nem tocar no contrato ASW-LA2.
     */
    @Synchronized
    fun previewStepMs(): Long {
        if (finalized || cancelled) return 0L
        val (stepS, _) = stepDecision()
        return (stepS * 1000.0 + 0.5).toLong().coerceAtLeast(1L)
    }

    /**
     * ASW7E3 §2.1 — linha de recibo da decisão do governador térmico para a
     * passada da prévia do bloco aberto (a última `previewStepMs`, do instante
     * do agendamento). `null` quando a agenda não usa o governador (G0..G3).
     */
    @Synchronized
    fun previewCadenceReceipt(passIndex: Int): LiveCadenceReceiptLine? =
        lastDecision?.receiptLine(passIndex)

    /** PCM da janela `[ws, we)` + `padSamples` de silêncio digital, em bytes S16LE. */
    @Synchronized
    fun readWindowPcmBytes(wsSample: Long, weSample: Long, padSamples: Long = 0L): ByteArray =
        readWindowPcmDetailed(wsSample, weSample, padSamples).bytes

    /** ASW5E §2.2 — PCM da janela com pedido/entregue, origem e alinhamento. */
    @Synchronized
    fun readWindowPcmDetailed(wsSample: Long, weSample: Long, padSamples: Long = 0L): LivePcmWindowRead =
        buffer.readWindow(wsSample, weSample, padSamples)

    /** PCM da janela como amostras (para decodificador/diagnóstico). */
    @Synchronized
    fun readWindowPcm(wsSample: Long, weSample: Long, padSamples: Long = 0L): ShortArray {
        val b = readWindowPcmBytes(wsSample, weSample, padSamples)
        val out = ShortArray(b.size / 2)
        for (i in out.indices) {
            out[i] = ((b[2 * i].toInt() and 0xFF) or ((b[2 * i + 1].toInt() and 0xFF) shl 8)).toShort()
        }
        return out
    }

    /**
     * Evidência de áudio da janela: VAD de pausa + silêncio absoluto, nas mesmas
     * fórmulas do harness, com as coordenadas ABSOLUTAS do fluxo (offset = ws).
     */
    private fun evidenceFor(wsSample: Long, weSample: Long): Pair<List<Evidence>, List<Evidence>> {
        if (weSample <= wsSample) return emptyList<Evidence>() to emptyList()
        val pcm = readWindowPcm(wsSample, weSample)
        if (pcm.isEmpty()) return emptyList<Evidence>() to emptyList()
        val vad = liveVadEvidenceWindow(pcm, wsSample)
        val abs = liveSilenceEvidenceAbsWindow(pcm, wsSample)
        return vad to abs
    }

    // ------------------------- agenda -------------------------

    /**
     * Passo (em segundos) da próxima passada e a decisão do governador (recibo).
     * O relógio não entra na condição de disparo; a chegada de PCM sim.
     */
    private fun stepDecision(): Pair<Double, LiveCadenceDecision?> = when (agenda) {
        LiveStreamAgenda.G0 -> Governor.stepSeconds(tdecHatS) to null
        LiveStreamAgenda.G1 -> 1.25 to null
        LiveStreamAgenda.G2 -> 1.75 to null
        LiveStreamAgenda.G3 -> 2.5 to null
        LiveStreamAgenda.PROFILE -> {
            val reading = cachedThermal()
            val adaptiveMs = Math.round(Governor.stepSeconds(tdecHatS) * 1000.0)
            val d = LiveStreamingGovernor.decide(profile, route, reading, adaptiveStepMs = adaptiveMs)
            lastDecision = d
            val stepS = if (d.adaptive) Governor.stepSeconds(tdecHatS) else d.stepMs / 1000.0
            stepS to d
        }
    }

    /**
     * ASW5H §2 — leitura térmica com cache de [LIVE_THERMAL_READ_MIN_INTERVAL_MS].
     *
     * O `onTick` é chamado a cada ~50 ms; ler o `PowerManager` a cada poll fazia
     * o headroom virar NaN depois da primeira leitura (ASW5G: 1/156 passadas
     * com valor). O cache limita a frequência ao regime de 1 Hz que funcionou
     * na sonda do lab e mantém a decisão do governador com leitura recente.
     */
    private fun cachedThermal(): LiveThermalReading {
        val now = clock.nowMs()
        val cached = thermalCached
        if (cached != null && now >= thermalCachedAtMs &&
            now - thermalCachedAtMs < thermalReadIntervalMs
        ) {
            return cached
        }
        val fresh = runCatching { thermal() }.getOrElse { LiveThermalReading.unavailable() }
        thermalCached = fresh
        thermalCachedAtMs = now
        return fresh
    }

    /** ASW5M §2.1(b) — conta o decode aplicado desta geometria `(ws, we)`. */
    private fun countDecodeOfGeometry(ws: Long, we: Long) {
        val k = ws to we
        decodedByGeometry[k] = (decodedByGeometry[k] ?: 0) + 1
    }

    /**
     * ASW5M §2.1(b) — pode repetir a geometria desta passada? R repetições por
     * geometria; `decodedByGeometry` já conta a passada que acabou de ser aplicada
     * (k decodes ⇒ k−1 repetições feitas ⇒ permite outra enquanto k ≤ R).
     */
    private fun repeatAllowedFor(plan: LivePassPlan): Boolean {
        if (asw5mUnlimited) return true
        val n = decodedByGeometry[plan.wsSample to plan.weSample] ?: 0
        return n <= asw5mRepeatR
    }

    /**
     * ASW5M §2.1(c) — **orçamento do Parar**, a cada agendamento: estima o custo
     * R1 (modo máximo) dos elos `FINAL_STOP` (até 32 s + cadência) que cobrem
     * `[schedWs, tailEndSample]`; acima de 2,5 s separa a parte mais antiga da
     * cauda pelo contrato e avança `schedWs` até voltar ao orçamento. A guarda
     * `≤ analysedEnd` impede avançar sobre áudio ainda não decodificado. Só roda
     * nas variantes ASW5M com orçamento ligado; o default NONE não a chama.
     */
    private fun enforceStopBudget(tailEndSample: Long, stepS: Double) {
        if (!(asw5mActive && asw5mBudgetOn)) return
        val tail = tailEndSample - schedWs
        if (tail <= 0L) return
        val capSamples = LiveStopBudget.capSamples(stepS)
        val st = committer.state
        val costMs = LiveStopBudget.finalCostMs(tail, capSamples, maxMode = true)
        st.budgetLastCostMs = costMs
        if (costMs <= LiveStopBudget.MAX_COST_MS) return
        st.budgetOverBudget += 1
        val allowed = LiveStopBudget.allowedTailSamples(capSamples, maxMode = true)
        val desiredStart = tailEndSample - allowed
        val newStart = minOf(desiredStart, analysedEnd)
        if (newStart <= schedWs) return
        val sep = if (level != "NONE") {
            separateUnconfirmedBefore(st, newStart, "?", contractMutant, st.lastEvidenceAbs)
        } else 0
        schedWs = maxOf(st.ws, newStart)
        st.budgetTrims += 1
        st.budgetSeparatedWords += sep
    }

    /** Próxima passada, se houver. Chamar no instante `t` (o relógio injetado). */
    @Synchronized
    fun onTick(): LivePassPlan? {        if (finalized || cancelled) return null
        if (draining) {
            if (!stopRequested || drainPending != null) return null
            // ASW5I — o clique durante o dreno de EOF preempta o dreno: a final
            // parte do ponto já drenado e fecha com a mesma garantia de tempo.
            if (drainWs > schedWs) schedWs = drainWs
            draining = false
        }
        val nowMs = clock.nowMs()
        if (stopRequested) {
            if (inFlight != null) return null
            if (finalApplied) return null
            // A passada final pode já estar agendada (em voo) ou aplicada.
            if (finalPlan != null) return null
            return scheduleFinal(nowMs)
        }
        if (inFlight != null) return null
        // ASW5E §2.1 — com teto de rota, uma janela de teto inteiramente já
        // analisada não pode prender a agenda em schedWs (o contrato pode
        // manter st.ws atrás de analysedEnd enquanto há pendência). Avança o
        // início para o fim analisado; o blocos seguintes continuam.
        val capRotaSamples = route.maxWindowMs?.takeIf { it > 0L }?.times(Pcm.SAMPLES_PER_MS)
        if (capRotaSamples != null && schedWs + capRotaSamples <= analysedEnd) schedWs = analysedEnd

        val captured = capturedSamples()
        val lagS = (captured - analysedEnd) / 16000.0
        if (lagS > 20.0) catchUp = true
        if (catchUp && lagS < 6.0) catchUp = false

        // ASW5I — a agenda não pode ficar presa atrás do que já foi analisado:
        // a janela de 16 s (ou catch-up) que termina antes de `analysedEnd` nunca
        // passaria do já analisado (`we <= analysedEnd`) e o áudio capturado
        // cresceria sem passada (cauda de 39 s no Longo). No primeiro caso, usa a
        // janela de 32 s do adiamento para a passada alcançar o áudio novo;
        // só quando nem 32 s alcançam o início é antecipado para analysedEnd-32 s.
        // ASW5J — o que fica para trás é SEPARADO pela regra do teto (forced),
        // nunca descartado como unresolved (a ASW5I resolvia tudo em unresolved e
        // perdia ~40 % da fala no Rápido/Longo). `resolvePendingUnresolved` saiu
        // do caminho de teto; o contrato só conta unresolved loop/presença-sem-
        // token/silêncio absoluto.
        val st0 = committer.state
        // ASW5L — H/I/bisect reproduzem a agenda como ela era na rodada; o default
        // (NONE) mantem o comportamento ASW5J/K. A candidata catch-up<=16s tambem
        // vale no conjunto H (min com catchUpMaxWindowMs).
        val catchCeilingMs = if (catchUp) catchUpEffectiveMaxMs else ceilingDeferMaxMs
        if (!asw5mActive && asw5lClampOn && schedWs + catchCeilingMs * 16L <= analysedEnd) {
            // Deixa 1 s de janela além do analisado para o próximo plano não
            // nascer com `we <= analysedEnd` (que não agenda passada nenhuma).
            val limite = analysedEnd - catchCeilingMs * 16L + 1000L * 16L
            separateUnconfirmedBefore(st0, limite, "?", contractMutant, st0.lastEvidenceAbs)
            if (asw5lI) resolvePendingUnresolvedAsW5i(st0, limite)
            schedWs = maxOf(st0.ws, limite)
        }

        val (stepS, decision) = stepDecision()
        val needS = stepS + if (firstTrigger) phaseMs / 1000.0 else 0.0
        if (captured <= analysedEnd || (captured - analysedEnd).toDouble() < needS * 16000.0) {
            return null
        }
        firstTrigger = false
        // Recibo de cadência por passada (perfil/efetivo/motivo/leitura).
        decision?.let { d -> cadence.record(passSeq, d) }
        // ASW5M §2.1(c) — orçamento do Parar a cada agendamento (variantes ASW5M).
        enforceStopBudget(captured, stepS)

        val plan: LivePassPlan
        if (catchUp) {
            val capRota = route.maxWindowMs
            val catchTeto = catchUpEffectiveMaxMs
            var catchWinBase = if (asw5lH) minOf(catchUpEffectiveMaxMs, 12000L + committer.state.ceilingDeferEpisode * 2000L)
                else minOf(catchTeto, 12000L + committer.state.ceilingDeferEpisode * 2000L)
            // ASW5I — se a janela de catch-up termina antes do já analisado, usa
            // a janela máxima (32 s; ASW5K candidata: o teto de catch-up) para a
            // passada alcançar o áudio novo.
            if (asw5lClampOn && schedWs + catchWinBase * 16L <= analysedEnd) catchWinBase = catchTeto
            val catchWinMs = if (capRota != null && capRota > 0L) minOf(catchWinBase, capRota) else catchWinBase
            var blkEnd = minOf(schedWs + catchWinMs * 16L, captured)
            if (failedAttemptsAtWs > 0) blkEnd = retryAlternative(schedWs, blkEnd)
            if (blkEnd <= schedWs) return null
            plan = buildPlan(nowMs, schedWs, blkEnd, Reason.STREAMING, blkEnd, false, 0L,
                capturedAtSchedule = captured, catchUp = true)
        } else {
            var capBase = if (committer.state.ceilingDeferEpisode > 0) ceilingDeferMaxMs else 16000L
            // ASW5I — a janela de 16 s não pode terminar antes do já analisado
            // (senão `we <= analysedEnd` prende a agenda); nesse caso usa o teto.
            if (asw5lClampOn && capBase < ceilingDeferMaxMs && schedWs + capBase * 16L <= analysedEnd) capBase = ceilingDeferMaxMs
            val capRota = route.maxWindowMs
            val capMs = if (capRota != null && capRota > 0L) minOf(capBase, capRota) else capBase
            var we = if (captured - schedWs > capMs * 16L) minOf(captured, schedWs + capMs * 16L) else captured
            if (failedAttemptsAtWs > 0) we = retryAlternative(schedWs, we)
            if (we <= schedWs) return null
            // ASW5M §2.1(a) — a repetição deliberada da geometria de 32 s é o único
            // caso em que `we == analysedEnd` pode ser agendado (como na H, a
            // segunda decodificação da mesma janela).
            val rt = repeatTarget
            val repeatNow = asw5mRule && asw5mRepeatR > 0 && rt != null &&
                schedWs == rt.first && we == rt.second
            if (we <= analysedEnd && failedAttemptsAtWs <= 0 && !repeatNow) return null
            plan = buildPlan(nowMs, schedWs, we, Reason.STREAMING, we, false, 0L, capturedAtSchedule = captured)
        }
        inFlight = plan
        repeatTarget = null
        return plan
    }

    /**
     * ASW5L §2 — helper da ASW5I (`resolvePendingUnresolved`), removido pela
     * ASW5J. Existe só para as variantes ASW5L_ASW5I/BISECT reproduzirem aquele
     * código; o default do produto não o chama (o teto usa
     * [separateUnconfirmedBefore]).
     */
    private fun resolvePendingUnresolvedAsW5i(st: StreamState, limitSample: Long): Int {
        val seen = mutableSetOf<Triple<String, Long, Long>>()
        var n = 0
        for (w in (st.pendingDiv + st.prevTail).sortedWith(compareBy<Word>({ it.approxStartSample }, { it.approxEndSample }))) {
            if (w.approxEndSample > limitSample) continue
            if (!seen.add(Triple(w.norm, w.approxStartSample, w.approxEndSample))) continue
            st.unresolvedDropped += 1
            st.unresolvedSpansLog.add(w.copy())
            if (inLoopRegion(st, w)) st.unresolvedLoopHeld += 1
            n += 1
        }
        if (n > 0) {
            st.pendingDiv = st.pendingDiv.filter { Triple(it.norm, it.approxStartSample, it.approxEndSample) !in seen }
            st.prevTail = st.prevTail.filter { Triple(it.norm, it.approxStartSample, it.approxEndSample) !in seen }
        }
        return n
    }

    /**
     * ASW5H §1 — geometria da retentativa: nunca o mesmo retângulo que falhou.
     * Devolve [plannedWe] quando não há falha pendente na origem; senão a
     * alternativa pré-registrada de [LiveRetryGeometry] (limitada ao planejado).
     */
    private fun retryAlternative(ws: Long, plannedWe: Long): Long {
        if (failedAttemptsAtWs <= 0 || failedWeAtWs <= ws) return plannedWe
        val alt = LiveRetryGeometry.alternative(ws, failedWeAtWs) ?: return plannedWe
        return if (alt < plannedWe) alt else plannedWe
    }

    private fun scheduleFinal(nowMs: Long): LivePassPlan {
        // ASW5E §2.1 — a rota HTP tem teto de janela; a passada final que
        // precisaria de mais tempo vira passadas finais encadeadas de até o
        // teto. Cada elo é FINAL_STOP (mesma regra de fechamento/alinhamento do
        // contrato); só o último leva o pad de 300 ms e fecha o estado.
        //
        // ASW5J — o teto da passada final vale para TODAS as rotas: 32 s mais
        // uma cadência (a rota com teto menor continua limitada por ele). O
        // que sobrar vira elos FINAL_STOP encadeados (cobertura sem lacuna); o
        // pendente que não se confirmou em cada elo intermediário é separado
        // pela regra do teto (forced), nunca descartado como unresolved.
        // ASW5L — H/I/bisect usam a final da rodada (teto só da rota; final única
        // cobre o resto, e.g. 64 s); o default mantém o teto 32 s + cadência da ASW5J.
        val (stepS, _) = stepDecision()
        // ASW5M §2.1(c) — o agendamento da final também respeita o orçamento do
        // Parar: separa o trecho mais antigo da cauda (forced) se o custo máximo
        // dos elos FINAL_STOP passar de 2,5 s.
        enforceStopBudget(finalAudioEndSample, stepS)
        if (!asw5lLegacyFinal) {
            val tetoBaseSamples = finalEloBaseMs * Pcm.SAMPLES_PER_MS + (stepS * 16000.0).toLong()
            // ASW6A §5.1 — na variante 28 s, o elo final também não passa dos
            // 30 s do encoder (28 s + cadência pode chegar a 30,5 s no Longo).
            val tetoFinalSamples = if (!ceiling28Variant) tetoBaseSamples
                else minOf(tetoBaseSamples, 30_000L * Pcm.SAMPLES_PER_MS)
            val capRotaSamples = route.maxWindowMs?.takeIf { it > 0L }?.times(Pcm.SAMPLES_PER_MS)
            val capSamples = if (capRotaSamples != null) minOf(capRotaSamples, tetoFinalSamples) else tetoFinalSamples
            if (schedWs + capSamples <= analysedEnd) schedWs = analysedEnd
            val remaining = finalAudioEndSample - schedWs
            val last = remaining <= capSamples
            val we = if (last) finalAudioEndSample else schedWs + capSamples
            val padSamples = if (last) tailPadMs * Pcm.SAMPLES_PER_MS else 0L
            val plan = buildPlan(
                scheduledMs = nowMs,
                wsSample = schedWs,
                weSample = we,
                reason = Reason.FINAL_STOP,
                decodeEndSample = we,
                decodeHadPad = last,
                padSamples = padSamples,
                capturedAtSchedule = finalAudioEndSample,
            )
            if (last) finalPlan = plan else finalPlan = null
            inFlight = plan
            return plan
        }
        val capSamples = route.maxWindowMs?.takeIf { it > 0L }?.times(Pcm.SAMPLES_PER_MS)
        if (capSamples != null && schedWs + capSamples <= analysedEnd) schedWs = analysedEnd
        val remaining = finalAudioEndSample - schedWs
        val last = capSamples == null || capSamples <= 0L || remaining <= capSamples
        val we = if (last) finalAudioEndSample else schedWs + capSamples!!
        val padSamples = if (last) tailPadMs * Pcm.SAMPLES_PER_MS else 0L
        val plan = buildPlan(
            scheduledMs = nowMs,
            wsSample = schedWs,
            weSample = we,
            reason = Reason.FINAL_STOP,
            decodeEndSample = we,
            decodeHadPad = last,
            padSamples = padSamples,
            capturedAtSchedule = finalAudioEndSample,
        )
        if (last) finalPlan = plan else finalPlan = null
        inFlight = plan
        return plan
    }

    private fun buildPlan(
        scheduledMs: Long,
        wsSample: Long,
        weSample: Long,
        reason: Reason,
        decodeEndSample: Long,
        decodeHadPad: Boolean,
        padSamples: Long,
        capturedAtSchedule: Long = 0L,
        catchUp: Boolean = false,
        drain: Boolean = false,
    ): LivePassPlan {
        val (ev, evAbs) = evidenceFor(wsSample, weSample)
        val p = LivePassPlan(
            passIndex = passSeq++,
            wsSample = wsSample,
            weSample = weSample,
            reason = reason,
            decodeEndSample = decodeEndSample,
            decodeHadPad = decodeHadPad,
            padSamples = padSamples,
            level = level,
            scheduledMs = scheduledMs,
            capturedAtSchedule = capturedAtSchedule,
            catchUp = catchUp,
            drain = drain,
            evidence = ev,
            evidenceAbs = evAbs,
        )
        return p
    }

    // ------------------------- Parar / Cancelar -------------------------

    /**
     * Clique em `Parar`: trava `finalAudioEndSample = capturedSamples` e registra
     * a decisão da passada em voo (regra dos 250 ms). A passada final (se
     * necessária) é agendada por [onTick] no mesmo instante.
     *
     * ASW5B §2.1 — a espera é medida a partir do CLIQUE: no instante do clique o
     * relógio da espera começa em zero (orçamento cheio de 250 ms), e a
     * passada é promovida se **concluir até 250 ms depois do clique**. O valor
     * `atMs - inflight.scheduledMs` (início da passada) NUNCA entra nesta
     * decisão — era o defeito do `asw5-n1a-voo-fim-1` (espera real de 5–10 ms).
     */
    @Synchronized
    fun requestStop(atMs: Long = clock.nowMs()): LiveStopResult {
        if (stopRequested) return stopResult ?: LiveStopResult(atMs, finalAudioEndSample, planStopClick(false, null))
        stopRequested = true
        stopClickMs = atMs
        finalAudioEndSample = capturedSamples()
        val inflight = inFlight
        val plan: LiveStopClickPlan
        if (inflight != null) {
            // Referencial do CLIQUE: decorrido desde o clique = 0 ms neste instante.
            val elapsedSinceClick = maxOf(0L, atMs - stopClickMs)
            val reuse = if (inflight.reason == Reason.FINAL_STOP) null else reuseDecisionFor(inflight, finalAudioEndSample)
            plan = planStopClick(true, elapsedSinceClick, reuse)
            // O desfecho (reuso/descarte) ainda não existe: o recibo registra o
            // orçamento agora e `realWaitMs` quando a passada concluir/preemptar.
            inflightReceipt = LiveInflightReceipt(
                atClick = true,
                waitMs = LIVE_INFLIGHT_WAIT_MS,
                reused = false,
                reason = if (inflight.reason == Reason.FINAL_STOP) "FINAL_STOP_JA_EM_VOO" else "AGUARDANDO_250MS",
                realWaitMs = null,
            )
        } else {
            plan = planStopClick(false, null)
            inflightReceipt = plan.receipt
        }
        return LiveStopResult(atMs, finalAudioEndSample, plan).also { stopResult = it }
    }

    /**
     * Equivalência de fechamento da passada em voo (C2/§3.4): só reaproveita se
     * o fim lógico coincide com o fim do áudio, a geração/cobertura conferem e o
     * fechamento é equivalente (já tinha pad, ou não há nova fala após a janela).
     */
    private fun reuseDecisionFor(inflight: LivePassPlan, finalEnd: Long): ReuseDecision {
        val residual = finalEnd - inflight.weSample
        val closureOk = inflight.decodeHadPad ||
            (residual <= 0L && residual >= -Contract.STOP_TAIL_PAD_MS * 16L)
        return reuseInflightDecision(
            finalEnd = finalEnd,
            inflightDecodeEnd = inflight.weSample,
            inflightGeneration = generation,
            currentGeneration = generation,
            analysedStart = inflight.wsSample,
            windowStart = inflight.wsSample,
            decodeHadPad = inflight.decodeHadPad,
            trailingSilenceOk = closureOk,
        )
    }

    /**
     * A passada em voo deve ser abortada cooperativamente (250 ms estourados)?
     *
     * ASW5B §2.1 — o orçamento é contado **do clique**: a passada em voo ganha
     * 250 ms depois do `Parar` para terminar; só então a preempção cooperativa
     * entra. Antes o teste era `atMs - inflight.scheduledMs >= 250`, que já
     * nascia verdadeiro para qualquer passada iniciada há mais de 250 ms (o
     * caso comum) e abortava a passada ~5 ms depois do clique.
     */
    @Synchronized
    fun shouldPreempt(atMs: Long = clock.nowMs()): Boolean {
        if (!stopRequested || stopClickMs < 0L) return false
        val inflight = inFlight ?: return false
        // A passada FINAL_STOP nunca é preemptada: ela é o fecho obrigatório
        // (C1/C2). A preempção cooperativa vale só para passada STREAMING.
        if (inflight.reason == Reason.FINAL_STOP) return false
        return atMs - stopClickMs >= LIVE_INFLIGHT_WAIT_MS
    }

    /**
     * INT-3 §2.2 — `true` quando [plan] ainda é a passada em voo. Usado pelo
     * vigia de passada presa antes de cancelar no nativo (um callback atrasado
     * de uma passada já concluída não pode atingir a seguinte).
     */
    @Synchronized
    fun isActivePlan(plan: LivePassPlan): Boolean = inFlight === plan || drainPending === plan

    /**
     * INT-3 §2.2 — descarta a passada [plan] interrompida por demora excessiva:
     * NÃO aplica o decode vazio, NÃO avança `schedWs` e NÃO conta falha; o
     * áudio continua no buffer/spool e a próxima passada cobre o MESMO trecho
     * com mais áudio. Vale também para o dreno de EOF (a próxima leitura do
     * dreno recomeça no mesmo `drainWs`). A passada final (`FINAL_STOP`) nunca
     * chega aqui.
     */
    @Synchronized
    fun discardPreemptedPass(plan: LivePassPlan): Boolean {
        if (finalized || cancelled) return false
        if (plan.reason == Reason.FINAL_STOP) return false
        if (inFlight === plan) {
            inFlight = null
            stallPreemptions += 1
            return true
        }
        if (drainPending === plan) {
            drainPending = null
            stallPreemptions += 1
            return true
        }
        return false
    }

    /** Cancelamento do usuário: terminal `CANCELLED`; nada novo é confirmado (ESPEC §3.3). */
    @Synchronized
    fun cancel(): JobTerminalState {
        if (finalized) return committer.terminalOrNull() ?: JobTerminalState.CANCELLED
        cancelled = true
        finalized = true
        inFlight = null
        finalPlan = null
        buffer.closeHistory()
        val t = committer.cancel()
        return t
    }

    // ------------------------- conclusão de passada -------------------------

    /**
     * Aplica a decodificação da passada em voo. Se o `Parar` chegou durante o
     * decode:
     * - até 250 ms **depois do clique** e equivalência aceita: promove a passada
     *   a `FINAL_STOP` (zero re-decode) e fecha;
     * - até 250 ms depois do clique sem equivalência: consome normalmente e a
     *   final roda;
     * - acima dos 250 ms desde o clique: descarta o resultado obsoleto
     *   (`applied=false`) e a final roda. A espera REAL (`realWaitMs`) vai no
     *   recibo, separada do orçamento (`waitMs`).
     */
    @Synchronized
    fun onPassCompleted(
        plan: LivePassPlan,
        decode: LiveWindowDecode,
        decodeSecondsOverride: Double? = null,
        preempted: Boolean = false,
        decodeStartedAtMs: Long? = null,
    ): LivePassOutcome? {
        if (finalized || cancelled) return null
        if (inFlight !== plan) return null
        val nowMs = clock.nowMs()
        var reused = false
        if (stopRequested && finalPlan == null && plan.reason != Reason.FINAL_STOP) {
            val waitRealMs = maxOf(0L, nowMs - stopClickMs)
            inflightRealWaitMs = waitRealMs
            val withinWait = waitRealMs <= LIVE_INFLIGHT_WAIT_MS
            val decision = stopResult?.plan
            if (!withinWait) {
                // Passada obsoleta: descarta sem tocar no estado.
                inFlight = null
                val reason = if (preempted) "PREEMPTADO_APOS_250MS" else "NAO_CONCLUIU_EM_250MS"
                if (preempted) preemptions += 1
                inflightReceipt = LiveInflightReceipt(true, LIVE_INFLIGHT_WAIT_MS, false, reason, waitRealMs)
                return LivePassOutcome(plan, null, applied = false, reusedInflight = false)
            }
            val reuseAllowed = decision?.reuseInflight == true
            if (reuseAllowed) {
                reused = true
                inflightReceipt = LiveInflightReceipt(true, LIVE_INFLIGHT_WAIT_MS, true, "REUSO_OK", waitRealMs)
            } else {
                inflightReceipt = LiveInflightReceipt(
                    atClick = true,
                    waitMs = LIVE_INFLIGHT_WAIT_MS,
                    reused = false,
                    reason = decision?.reason ?: "SEM_EQUIVALENCIA_FECHAMENTO",
                    realWaitMs = waitRealMs,
                )
            }
        }
        val effectiveReason = if (reused) Reason.FINAL_STOP else plan.reason
        val effectivePad = if (reused) true else plan.decodeHadPad
        val result = bridge.onDecode(
            decode = decode,
            wsSample = plan.wsSample,
            weSample = plan.weSample,
            reason = effectiveReason,
            decodeEndSample = plan.decodeEndSample,
            decodeHadPad = effectivePad,
            evidence = plan.evidence,
            evidenceAbs = plan.evidenceAbs,
            passIndex = plan.passIndex,
        )
        inFlight = null
        // ASW5M §2.1(b) — decodes aplicados por geometria (limite R por geometria).
        if (!reused && plan.reason == Reason.STREAMING) countDecodeOfGeometry(plan.wsSample, plan.weSample)
        // ASW5B §2.4 — a janela foi aplicada: a contagem de retentativas da
        // origem zera (a próxima falha é de outra janela).
        failedAttemptsAtWs = 0
        failedWeAtWs = -1L
        if (reused) {
            finalApplied = true
            finalPlan = plan
            finalCommittedPrefixCut = result.committedPrefixCut
        }
        val state = committer.state
        val wsBefore = plan.wsSample
        if (result.degenerateHold) {
            // ASW6A §5.3 — espera: não despeja em forced, não altera prevTail e
            // não marca o áudio como analisado; a próxima passada cobre o trecho.
            schedWs = maxOf(state.ws, plan.wsSample)
            val decodeS = decodeSecondsOverride ?: (nowMs - plan.scheduledMs) / 1000.0
            tdecHatS = Governor.updateHat(tdecHatS, decodeS)
            recordTrace(plan, decode, result, nowMs, reused, decodeS, decodeStartedAtMs, schedWsAfter = schedWs)
            return LivePassOutcome(plan, result, applied = true, reusedInflight = reused)
        }
        // O harness da linha PC fecha o `captured` da ITERAÇÃO EM QUE A PASSADA
        // FOI AGENDADA (val capturado pela closure `after`), não o do fim do
        // decode. O C5 expôs isto: com `capturedSamples()` do completion o
        // `blkEnd < captured` do catch-up dava outra origem de janela.
        val capturedNow = plan.capturedAtSchedule
        // Após a passada (espelho do harness da linha PC).
        // ASW5E §2.1 — elo intermediário da final encadeada: a agenda continua
        // no fim do elo, sem reordenar/trim do estado (a junção é do contrato;
        // o próximo elo é outra FINAL_STOP até o fim do áudio).
        val finalEloIntermediario = !reused && plan.reason == Reason.FINAL_STOP &&
            plan.weSample < finalAudioEndSample
        if (finalEloIntermediario) {
            analysedEnd = maxOf(analysedEnd, plan.weSample)
            buffer.addAnalysed(plan.wsSample, plan.weSample)
            // ASW5J — o que sobrar do elo (pendente que não se confirmou na
            // janela) é separado pela regra do teto antes do próximo elo: as
            // palavras elegíveis ficam em forced (texto preservado) e só
            // loop/presença-sem-token/silêncio saem como unresolved.
            // ASW5L — H/I/bisect (finais legadas) não separam no elo.
            if (!asw5lLegacyFinal && level != "NONE") {
                separateUnconfirmedBefore(state, plan.weSample, "?", contractMutant, plan.evidenceAbs)
            }
            schedWs = plan.weSample
            finalPlan = null
        } else if (plan.catchUp) {
            analysedEnd = maxOf(analysedEnd, plan.weSample)
            buffer.addAnalysed(plan.wsSample, plan.weSample)
            // ASW5I — o início da próxima janela nunca regride atrás da janela atual
            // (a fallback `state.ws` reabria a cauda em dezenas de segundos).
            var desired = if (asw5lSchedWsOld) {
                if (plan.weSample < capturedNow) plan.weSample - 2000L * 16L else state.ws
            } else maxOf(state.ws, plan.weSample - 2000L * 16L)
            if (result.trim != null) desired = maxOf(desired, result.trim)
            var nw = desired
            val firstUnc = if (level == "NONE") null else earliestUnconfirmedStart(state)
            // ASW5I — o adiamento do teto só vale abaixo da janela máxima (32 s);
            // no teto, a agenda separa/resolve de forma honesta e avança.
            // ASW5M §2.1(a)(b) — no teto, com R ainda não esgotado, a agenda segura
            // a origem e a passada de 32 s é decodificada de novo (como na H); depois
            // de R repetições da mesma geometria, separa pelo contrato e avança.
            val winSamples = plan.weSample - plan.wsSample
            val atCeiling = winSamples >= ceilingDeferMaxMs * 16L
            val asw5mRepeat = asw5mRule && asw5mRepeatR > 0
            val hold = if (asw5mRepeat) {
                result.deferred && (!atCeiling || repeatAllowedFor(plan))
            } else {
                result.deferred && (asw5lRepeatHold || !atCeiling)
            }
            if (hold) {
                if (asw5mRepeat && atCeiling) {
                    state.repeatHeld += 1
                    repeatTarget = plan.wsSample to plan.weSample
                }
                nw = wsBefore
            } else if (asw5mRepeat && result.deferred && atCeiling) {
                state.repeatBlockedByR += 1
                separateUnconfirmedBefore(state, plan.weSample, "?", contractMutant, plan.evidenceAbs)
                nw = result.trim ?: maxOf(state.ws, plan.weSample - 2000L * 16L)
            } else if (firstUnc != null && desired > firstUnc) {
                if (firstUnc > wsBefore) {
                    nw = firstUnc
                    state.schedDeferredAdvances += 1
                } else {
                    val sepMoved = separateUnconfirmedBefore(state, desired, "?", contractMutant, plan.evidenceAbs)
                    val nowFirst = earliestUnconfirmedStart(state)
                    val provNow = state.pendingDiv + state.prevTail
                    val presentNow = provNow.isNotEmpty() && provNow.any { cw ->
                        decode.words.any { Contract.wordsAgree(cw.norm, Contract.norm(it)) }
                    }
                    val deferMax = if (provNow.any { presenceWithoutToken(state, it) })
                        Contract.CEILING_DEFER_PRESENCE_MAX else Contract.CEILING_DEFER_MAX
                    nw = when {
                        sepMoved == 0 && nowFirst != null && nowFirst <= desired && presentNow &&
                            state.ceilingDeferEpisode < deferMax &&
                            (if (asw5mRule) !atCeiling else (asw5lRepeatHold || !atCeiling)) -> {
                            state.ceilingDeferred += 1
                            state.ceilingDeferEpisode += 1
                            wsBefore
                        }
                        nowFirst == null || nowFirst > desired -> desired
                        nowFirst > wsBefore -> {
                            state.schedDeferredAdvances += 1
                            nowFirst
                        }
                        else -> desired
                    }
                }
            }
            schedWs = nw
        } else {
            analysedEnd = maxOf(analysedEnd, plan.weSample)
            buffer.addAnalysed(plan.wsSample, plan.weSample)
            val winSamples2 = plan.weSample - plan.wsSample
            val atCeiling2 = winSamples2 >= ceilingDeferMaxMs * 16L
            if (asw5mRule && asw5mRepeatR > 0 && result.deferred && atCeiling2) {
                // ASW5M §2.1(a)(b) — o teto de 32 s deferido volta a ser decodificado
                // (segura a origem, como na H) enquanto R repetições não se esgotaram;
                // depois, separa pelo contrato (forced) e avança como o default.
                if (repeatAllowedFor(plan)) {
                    state.repeatHeld += 1
                    repeatTarget = plan.wsSample to plan.weSample
                    schedWs = result.trim ?: maxOf(state.ws, plan.wsSample)
                } else {
                    state.repeatBlockedByR += 1
                    separateUnconfirmedBefore(state, plan.weSample, "?", contractMutant, plan.evidenceAbs)
                    schedWs = result.trim ?: maxOf(state.ws, plan.weSample - 2000L * 16L)
                }
            } else if (asw5lH) {
                schedWs = result.trim ?: state.ws
            } else if (result.deferred && atCeiling2) {
                if (variant == Mutant.ASW5L_BISECT_ADVANCE_2S) {
                    // bissecção: reverte só o avanço we-2s/separação no teto da ASW5I.
                    schedWs = result.trim ?: maxOf(state.ws, plan.wsSample)
                } else {
                // ASW5J — adiamento do teto na janela máxima: separa o que está
                // até `we` pela regra do teto (elegíveis vão para forced; o
                // contrato só conta unresolved loop/presença-sem-token/silêncio)
                // e avança a agenda. Nunca resolve pendência como unresolved
                // (a ASW5I fazia isso e perdia fala).
                separateUnconfirmedBefore(state, plan.weSample, "?", contractMutant, plan.evidenceAbs)
                if (asw5lI) resolvePendingUnresolvedAsW5i(state, plan.weSample)
                schedWs = result.trim ?: maxOf(state.ws, plan.weSample - 2000L * 16L)
                }
            } else {
                // ASW5I — sem trim, a próxima janela parte do início atual (nunca de um
                // `state.ws` antigo): a cauda não volta a crescer para trás.
                schedWs = result.trim ?: if (asw5lSchedWsOld) state.ws else maxOf(state.ws, plan.wsSample)
            }
        }
        val decodeS = decodeSecondsOverride ?: (nowMs - plan.scheduledMs) / 1000.0
        tdecHatS = Governor.updateHat(tdecHatS, decodeS)
        if (plan.reason == Reason.FINAL_STOP && (reused || plan.weSample >= finalAudioEndSample)) {
            finalApplied = true
            finalPlan = plan
            finalCommittedPrefixCut = result.committedPrefixCut
        }
        recordTrace(plan, decode, result, nowMs, reused, decodeS, decodeStartedAtMs, schedWsAfter = schedWs)
        return LivePassOutcome(plan, result, applied = true, reusedInflight = reused)
    }

    private fun recordTrace(
        plan: LivePassPlan,
        decode: LiveWindowDecode,
        result: PassResult,
        completedMs: Long,
        reused: Boolean,
        decodeS: Double,
        decodeStartedAtMs: Long? = null,
        decodeEndedAtMs: Long? = null,
        schedWsAfter: Long = -1L,
    ) {
        val st = committer.state
        val reading = lastDecision?.thermal
        val telem = decode.telemetry
        val endedMs = decodeEndedAtMs ?: completedMs
        val fila = telem?.queueMs
            ?: decodeStartedAtMs?.let { maxOf(0L, it - plan.scheduledMs) }
        val infer = telem?.inferMs
            ?: decodeStartedAtMs?.let { maxOf(0L, endedMs - it) }
        traceList.add(
            LiveStreamTrace(
                seq = traceSeq++,
                scheduledMs = plan.scheduledMs,
                completedMs = completedMs,
                wsSample = plan.wsSample,
                weSample = plan.weSample,
                reason = plan.reason,
                decodeHadPad = plan.decodeHadPad,
                padSamples = plan.padSamples,
                level = result.level,
                result = result,
                committedCount = st.committed.size,
                provisionalCount = st.pendingDiv.size + st.prevTail.size,
                committedText = result.committedText,
                forcedText = result.forcedText,
                provisionalText = result.provisionalText,
                pendingDiv = result.pendingDiv,
                catchUp = plan.catchUp,
                drain = plan.drain,
                passIndex = plan.passIndex,
                decodeEndSample = plan.decodeEndSample,
                decodeS = decodeS,
                words = decode.words,
                segments = decode.segments,
                cadence = lastDecision?.receiptLine(plan.passIndex),
                thermalStatus = reading?.thermalStatus ?: 0,
                headroom = reading?.headroom,
                skinC = reading?.skinC,
                queueMs = fila,
                inferMs = infer,
                voltasCpu = telem?.voltasCpu ?: 0,
                passosCpu = telem?.passosCpu ?: 0,
                passosHtp = telem?.passosHtp ?: 0,
                motivoVoltaCpu = telem?.motivoVoltaCpu,
                tokensGerados = telem?.tokensGerados ?: 0,
                tokensPrompt = telem?.tokensPrompt ?: 0,
                decodersCpuCarregados = telem?.decodersCpuCarregados ?: false,
                loopAbortado = telem?.loopAbortado ?: false,
                loopMotivo = telem?.loopMotivo,
                loopTokensDescartados = telem?.loopTokensDescartados ?: 0,
                voltasCpuLimiteSemLoop = telem?.voltasCpuLimiteSemLoop ?: 0,
                truncado = telem?.truncado ?: false,
                pcmRead = decode.pcmRead,
                evidenceSha256 = evidenceDigest(plan.evidence),
                evidenceAbsSha256 = evidenceDigest(plan.evidenceAbs),
                capturedAtScheduleSample = plan.capturedAtSchedule,
                schedWsAfterSample = schedWsAfter,
            )
        )
    }

    /**
     * ASW5B §2.4 — falha de decode de uma passada, com o desfecho HONESTO:
     *
     * 1. **Recuperável** (a origem da janela ainda cabe no teto e há tentativas):
     *    a passada é descartada sem publicar nada e SEM avançar `schedWs`, de
     *    modo que a próxima janela cobre o mesmo áudio (recuperação real). Não
     *    é perda: não vira `lost`.
     * 2. **Irrecuperável por teto** (`MAX_DECODE_ATTEMPTS` esgotado na mesma
     *    origem): o trecho passa a contar em [uncoveredSamples] e a agenda avança
     *    para não travar a sessão. Isso É perda de áudio → terminal `ERROR`.
     * 3. **Passada `FINAL_STOP`**: o `Parar` precisa fechar com `FINAL_STOP` e
     *    pad mesmo depois de falhas. A final é retentada até o teto; esgotado, a
     *    passada final é **aplicada vazia** (geometria + pad preservados, trecho
     *    contado como não coberto) para que o recibo tenha FINAL_STOP.
     *
     * @return `applied=false` (nada publicado) — o chamador não deve publicar.
     */
    @Synchronized
    fun onPassFailed(plan: LivePassPlan, failure: LiveDecodeFailure): LivePassOutcome? {
        if (finalized || cancelled) return null
        if (inFlight !== plan) return null
        inFlight = null
        decodeFailures += 1
        decodeFailedSamples += maxOf(0L, plan.weSample - plan.wsSample) + plan.padSamples
        failureList.add(failure.withGeometry(plan).withThermal(cachedThermal()).copy(atMs = clock.nowMs()))
        // ASW5H §1 — guarda a geometria que acabou de falhar: a retentativa na
        // mesma origem precisa ser OUTRO retângulo (determinístico ≠ repetir).
        failedWeAtWs = plan.weSample
        if (plan.reason == Reason.FINAL_STOP) {
            val isLast = plan.weSample >= finalAudioEndSample
            failedAttemptsAtWs += 1
            // O fecho do Parar não pode desaparecer por falha de decode: depois do
            // teto, aplica a FINAL_STOP vazia (o trecho fica sem cobertura). Num
            // elo intermediário da final encadeada, esgotado o teto, o trecho
            // fica descoberto e a cadeia segue para o próximo elo (o último
            // ainda garante a final com pad).
            // ASW5H §1 (declarado): a FINAL_STOP é o fecho obrigatório — mantém o
            // orçamento de 2 tentativas e não muda geometria; depois disso aplica
            // vazia com pad (o áudio fica em uncovered honesto).
            if (failedAttemptsAtWs >= MAX_DECODE_ATTEMPTS) {
                uncoveredSamples += maxOf(0L, plan.weSample - plan.wsSample)
                if (!isLast) {
                    analysedEnd = maxOf(analysedEnd, plan.weSample)
                    buffer.addAnalysed(plan.wsSample, plan.weSample)
                    schedWs = plan.weSample
                    failedAttemptsAtWs = 0
                    failedWeAtWs = -1L
                    finalPlan = null
                    return LivePassOutcome(plan, null, applied = false, reusedInflight = false)
                }
                finalPlan = plan
                finalApplied = true
                failedAttemptsAtWs = 0
                failedWeAtWs = -1L
                val result = bridge.onDecode(
                    decode = LiveWindowDecode(),
                    wsSample = plan.wsSample,
                    weSample = plan.weSample,
                    reason = Reason.FINAL_STOP,
                    decodeEndSample = plan.decodeEndSample,
                    decodeHadPad = true,
                    evidence = plan.evidence,
                    evidenceAbs = plan.evidenceAbs,
                    passIndex = plan.passIndex,
                )
                recordTrace(plan, LiveWindowDecode(), result, clock.nowMs(), reused = false, decodeS = 0.0)
                return LivePassOutcome(plan, result, applied = true, reusedInflight = false)
            }
            // Retenta a final: `finalPlan` segue nulo para o onTick reagendar.
            finalPlan = null
            return LivePassOutcome(plan, null, applied = false, reusedInflight = false)
        }
        failedAttemptsAtWs += 1
        val semAlternativa = LiveRetryGeometry.alternative(plan.wsSample, plan.weSample) == null
        if (failedAttemptsAtWs >= MAX_DECODE_ATTEMPTS || semAlternativa) {
            // Teto de retentativa: o trecho fica descoberto e a agenda avança.
            uncoveredSamples += maxOf(0L, plan.weSample - plan.wsSample)
            analysedEnd = maxOf(analysedEnd, plan.weSample)
            buffer.addAnalysed(plan.wsSample, plan.weSample)
            schedWs = plan.weSample
            failedAttemptsAtWs = 0
            failedWeAtWs = -1L
        }
        return LivePassOutcome(plan, null, applied = false, reusedInflight = false)
    }

    /** Falha de decode contada (nunca silenciosa). Telemetria — não é perda. */
    @Synchronized
    fun noteDecodeFailure(samples: Long) {
        decodeFailures += 1
        decodeFailedSamples += maxOf(0L, samples)
    }

    /** Falhas de decode observadas (diagnóstico/recibo). */
    fun decodeFailureCount(): Int = decodeFailures

    /** Amostras de janelas que falharam (telemetria; recuperáveis não viram perda). */
    fun decodeFailedSamples(): Long = decodeFailedSamples

    /** ASW5B §2.4 — amostras que ficaram SEM cobertura por falha de decode. */
    fun uncoveredSamples(): Long = uncoveredSamples

    /** ASW5B §2.4 — relatório de cada falha de decode (tipo, fase, rota, janela, térmica). */
    fun decodeFailures(): List<LiveDecodeFailure> = failureList.toList()

    /** ASW5B §2.1 — preempções cooperativas contadas (depois do orçamento do clique). */
    fun preemptionCount(): Int = preemptions
    /** INT-3 §2.2 — passadas presas interrompidas no nativo (não contam como falha). */
    fun stallPreemptionCount(): Int = stallPreemptions

    /** Marca que a passada em voo foi abortada por preempção cooperativa (orçamento do clique). */
    @Synchronized
    fun notePreemption() {
        preemptions += 1
    }

    /** Falha da fonte de captura: o terminal honesto é `ERROR` (perda contada). */
    @Synchronized
    fun noteSourceFailure() {
        sourceFailed = true
    }

    @Synchronized
    fun isSourceFailed(): Boolean = sourceFailed

    // ------------------------- dreno de EOF -------------------------

    /**
     * A fonte terminou (EOF) sem `Parar`: drena o restante em blocos de 12 s,
     * último `FINAL_STOP` com o pad configurado (mesmo desenho do harness).
     */
    @Synchronized
    fun beginEofDrain(atMs: Long = clock.nowMs()) {
        if (finalized || cancelled || stopRequested) return
        draining = true
        drainWs = schedWs
        drainInstantMs = atMs
        drainPending = null
    }

    fun isDraining(): Boolean = draining

    /** Próximo bloco do dreno (decodificar e chamar [completeDrain]). */
    @Synchronized
    fun nextDrainPlan(): LivePassPlan? {
        if (finalized || cancelled || !draining) return null
        if (stopRequested) return null
        if (drainPending != null) return null
        val total = capturedSamples()
        if (drainWs >= total) return null
        var blkEnd = minOf(drainWs + 12000L * 16L, total)
        // ASW5H §1 — retentativa do dreno com geometria diferente (blocos
        // STREAMING; o bloco final `FINAL_STOP` mantém o fecho obrigatório).
        if (failedAttemptsAtWs > 0 && blkEnd < total) blkEnd = retryAlternative(drainWs, blkEnd)
        if (blkEnd <= drainWs) return null
        val last = blkEnd >= total
        val plan = buildPlan(
            scheduledMs = drainInstantMs,
            wsSample = drainWs,
            weSample = blkEnd,
            reason = if (last) Reason.FINAL_STOP else Reason.STREAMING,
            decodeEndSample = blkEnd,
            decodeHadPad = last,
            padSamples = if (last) tailPadMs * Pcm.SAMPLES_PER_MS else 0L,
            drain = true,
        )
        drainPending = plan
        drainLast = last
        return plan
    }

    /** Aplica um bloco do dreno (decodificação já obtida). */
    @Synchronized
    fun completeDrain(
        plan: LivePassPlan,
        decode: LiveWindowDecode,
        decodeStartedAtMs: Long? = null,
    ): PassResult? {
        if (finalized || cancelled) return null
        if (drainPending !== plan) return null
        drainPending = null
        val result = bridge.onDecode(
            decode = decode,
            wsSample = plan.wsSample,
            weSample = plan.weSample,
            reason = plan.reason,
            decodeEndSample = plan.decodeEndSample,
            decodeHadPad = plan.decodeHadPad,
            evidence = plan.evidence,
            evidenceAbs = plan.evidenceAbs,
            passIndex = plan.passIndex,
        )
        val st = committer.state
        analysedEnd = maxOf(analysedEnd, plan.weSample)
        buffer.addAnalysed(plan.wsSample, plan.weSample)
        failedAttemptsAtWs = 0
        failedWeAtWs = -1L
        traceList.add(
            LiveStreamTrace(
                seq = traceSeq++,
                scheduledMs = drainInstantMs,
                completedMs = drainInstantMs,
                wsSample = plan.wsSample,
                weSample = plan.weSample,
                reason = plan.reason,
                decodeHadPad = plan.decodeHadPad,
                padSamples = plan.padSamples,
                level = result.level,
                result = result,
                committedCount = st.committed.size,
                provisionalCount = st.pendingDiv.size + st.prevTail.size,
                committedText = result.committedText,
                forcedText = result.forcedText,
                provisionalText = result.provisionalText,
                pendingDiv = result.pendingDiv,
                catchUp = false,
                drain = true,
                passIndex = plan.passIndex,
                decodeEndSample = plan.decodeEndSample,
                words = decode.words,
                segments = decode.segments,
                cadence = lastDecision?.receiptLine(plan.passIndex),
                thermalStatus = lastDecision?.thermal?.thermalStatus ?: 0,
                headroom = lastDecision?.thermal?.headroom,
                skinC = lastDecision?.thermal?.skinC,
                queueMs = decode.telemetry?.queueMs
                    ?: decodeStartedAtMs?.let { maxOf(0L, it - plan.scheduledMs) },
                inferMs = decode.telemetry?.inferMs
                    ?: decodeStartedAtMs?.let { maxOf(0L, clock.nowMs() - it) },
                evidenceSha256 = evidenceDigest(plan.evidence),
                evidenceAbsSha256 = evidenceDigest(plan.evidenceAbs),
                capturedAtScheduleSample = plan.capturedAtSchedule,
                voltasCpu = decode.telemetry?.voltasCpu ?: 0,
                passosCpu = decode.telemetry?.passosCpu ?: 0,
                passosHtp = decode.telemetry?.passosHtp ?: 0,
                motivoVoltaCpu = decode.telemetry?.motivoVoltaCpu,
                tokensGerados = decode.telemetry?.tokensGerados ?: 0,
                tokensPrompt = decode.telemetry?.tokensPrompt ?: 0,
                decodersCpuCarregados = decode.telemetry?.decodersCpuCarregados ?: false,
                loopAbortado = decode.telemetry?.loopAbortado ?: false,
                loopMotivo = decode.telemetry?.loopMotivo,
                loopTokensDescartados = decode.telemetry?.loopTokensDescartados ?: 0,
                voltasCpuLimiteSemLoop = decode.telemetry?.voltasCpuLimiteSemLoop ?: 0,
                truncado = decode.telemetry?.truncado ?: false,
                pcmRead = decode.pcmRead,
            )
        )
        if (drainLast) {
            finalApplied = true
            finalPlan = plan
            drainPending = null
            draining = false
            return result
        }
        val nd = maxOf(plan.weSample - 2000L * 16L, result.trim ?: 0L)
        val firstUncD = if (level == "NONE") null else earliestUnconfirmedStart(st)
        drainWs = when {
            result.trim != null -> nd
            firstUncD != null && firstUncD > drainWs && firstUncD < nd -> {
                st.schedDeferredAdvances += 1
                firstUncD
            }
            else -> {
                if (level != "NONE") {
                    separateUnconfirmedBefore(st, nd, "?", contractMutant, plan.evidenceAbs)
                }
                nd
            }
        }
        return result
    }

    /** O dreno terminou (não há mais bloco; pode finalizar). */
    fun drainExhausted(): Boolean = draining && drainPending == null && drainWs >= capturedSamples()

    /**
     * ASW5B §2.4 — falha de decode de um bloco do dreno.
     *
     * Retenta uma vez (o bloco seguinte cobre o mesmo trecho); esgotado, o trecho
     * fica sem cobertura ([uncoveredSamples]) e o dreno avança — e, se era o
     * ÚLTIMO bloco, ele é aplicado vazio com `FINAL_STOP`, para que o fecho de
     * EOF nunca desapareça por falha do motor.
     *
     * @return o resultado do bloco fechado quando ele foi aplicado (fim do dreno);
     *         `null` nos demais casos.
     */
    @Synchronized
    fun failDrain(plan: LivePassPlan, failure: LiveDecodeFailure): PassResult? {
        if (finalized || cancelled) return null
        if (drainPending !== plan) return null
        decodeFailures += 1
        decodeFailedSamples += maxOf(0L, plan.weSample - plan.wsSample) + plan.padSamples
        failureList.add(failure.withGeometry(plan).withThermal(cachedThermal()).copy(atMs = clock.nowMs()))
        failedWeAtWs = plan.weSample
        failedAttemptsAtWs += 1
        val semAlternativa = LiveRetryGeometry.alternative(plan.wsSample, plan.weSample) == null
        if (failedAttemptsAtWs < MAX_DECODE_ATTEMPTS && !semAlternativa) {
            // Libera o plano para o chamador pedir outro: o bloco seguinte cobre o
            // MESMO trecho (drainWs não avança) com geometria DIFERENTE (ASW5H §1).
            drainPending = null
            return null
        }
        uncoveredSamples += maxOf(0L, plan.weSample - plan.wsSample)
        drainWs = plan.weSample
        failedAttemptsAtWs = 0
        failedWeAtWs = -1L
        // `drainPending` continua apontando para o plano: o fecho é aplicado vazio.
        return completeDrain(plan, LiveWindowDecode())
    }

    // ------------------------- terminal -------------------------

    /** Terminal corrente (null antes de finalizar/cancelar). */
    fun terminalOrNull(): JobTerminalState? = committer.terminalOrNull()

    /** Texto confirmado (COMMITTED), sem reescrita. */
    fun committedText(): String = committer.committedText()
    fun forcedText(): String = committer.forcedText()
    fun provisionalText(): String = committer.provisionalText()

    /**
     * ASW5B §2.2 — publicação na ordem do áudio, com a classe de cada palavra
     * (`COMMITTED`/`FORCED`/`PROVISIONAL`). É a fonte da exibição e do export:
     * as forçadas de uma janela ANTERIOR não podem aparecer depois das
     * confirmadas de janelas posteriores (defeito do N1-A).
     */
    fun orderedPublication(): LiveOrderedPublication = committer.orderedPublication()

    /**
     * Texto visível do contrato: confirmadas + forçadas intercaladas pela posição
     * no áudio, com a cauda provisória no fim da sequência.
     */
    fun displayText(): String = orderedPublication().text()

    /**
     * Texto final (acima de `finalize`): confirmadas + forçadas na ordem do
     * áudio. As classes seguem separadas em [forcedText]/[committedText] e na
     * publicação de [orderedPublication].
     */
    fun finalText(): String =
        LivePublicationOrder.order(committer.committedWords(), committer.forcedWords()).text()

    @Synchronized fun isStopRequested(): Boolean = stopRequested
    @Synchronized fun isFinalApplied(): Boolean = finalApplied
    @Synchronized fun isFinalized(): Boolean = finalized
    @Synchronized fun isCancelled(): Boolean = cancelled

    /**
     * Congela o estado (`finalize` do contrato), decide o terminal tipado e
     * devolve o recibo do Parar com a geometria final, o clique e a cobertura.
     */
    @Synchronized
    fun finalize(): LiveStopReceipt {
        if (finalized) {
            return committer.receipt(lostSamplesOverride = finalLostSamples)
        }
        finalized = true
        // ASW5B §2.4 — perda é só o que NÃO pode ser coberto: spool/IO, trechos
        // sem cobertura e falha da fonte. As amostras de janelas que falharam mas
        // foram recobertas por uma passada seguinte são telemetria
        // (`decodeFailedSamples`), nunca `lost` — antes elas viravam `ERROR`
        // mesmo com o áudio entregue.
        val lost = buffer.lostSamples() + uncoveredSamples +
            (if (sourceFailed) 1L else 0L)
        finalLostSamples = lost
        // ASW6A §5.4 — o resíduo relevante é o áudio ainda não analisado no
        // histórico (spool em arquivo), não o contador legado `spool.bytes`.
        val pendingSpool = buffer.pendingHistorySamples()
        committer.finalize(lostSamples = lost, pendingSpoolSamples = pendingSpool)
        val bound = if (stopRequested) finalAudioEndSample else capturedSamples()
        val gaps = buffer.coverage.gaps(0L, bound).size
        val clickToTerminalS = if (stopRequested && stopClickMs >= 0L) {
            (clock.nowMs() - stopClickMs) / 1000.0
        } else 0.0
        val fp = finalPlan?.let { p ->
            LiveFinalPassInfo(
                audioEndSample = p.weSample,
                windowEndSampleExact = p.weSample,
                padMs = p.padMs,
                committedPrefixCut = finalCommittedPrefixCut,
                seq = p.passIndex,
                reason = p.reason,
                stopFinalReasonOk = p.reason == Reason.FINAL_STOP,
            )
        }
        val recibo = committer.receipt(
            clickToTerminalS = clickToTerminalS,
            finalPass = fp,
            inflight = inflightReceipt,
            coverageGaps = gaps,
            lostSamplesOverride = lost,
        )
        // ASW5F §1 — o spool em arquivo é temporário da sessão: o recibo já
        // foi composto com o que era necessário e o arquivo é removido.
        buffer.closeHistory()
        return recibo
    }

    /** Maior janela observada (diagnóstico de teto). */
    fun maxWindowSamples(): Long = traces.maxOfOrNull { it.weSample - it.wsSample } ?: 0L
}
