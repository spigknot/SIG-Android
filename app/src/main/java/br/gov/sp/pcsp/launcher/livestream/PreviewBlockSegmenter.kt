package br.gov.sp.pcsp.launcher.livestream

import kotlin.math.min

/**
 * ASW7A §2.2 — segmentador CAUSAL de blocos do modo "ao vivo como prévia".
 *
 * Porte exato da regra pré-registrada na ASW6A (`PREREGISTRO-BLOCOS-ASW6A.md`,
 * célula C20-X0):
 *
 * - quadros de 320 amostras (20 ms) desde a amostra 0;
 * - dBFS = `20*log10(RMS/32768)`, RMS zero tratado como `-90 dBFS`;
 * - piso = percentil 10 dos últimos até 600 quadros (incluindo o atual), com
 *   índice `int(0.10*N)` em base zero sobre a lista ordenada;
 * - limiar = `min(p10 + 3.0, -48.0)` dBFS;
 * - quadro quieto = `dBFS <= limiar`;
 * - pausa confirmada no quadro `i` quando `i >= 11` e os 12 quadros mais
 *   recentes satisfazem o limiar corrente; o início da pausa é a amostra do
 *   primeiro dos 12 quadros;
 * - pausa mínima de 400 ms (além dos 12 quadros da sonda) para fechar bloco;
 * - piso de bloco de 2,0 s (pausa antes do piso não fecha);
 * - teto de 20 s, corte no quadro de menor energia entre os quadros dos
 *   últimos 2 s antes do teto (empate: quadro mais antigo), partição contígua;
 * - contexto 0 (o bloco é exatamente `[inicio, fim)`).
 *
 * O detector só usa áudio passado e aceita PCM em pedaços de qualquer tamanho
 * (inclusive byte ímpar), como o microfone entrega. Alimentado em pedaços ou de
 * uma vez, produz a MESMA segmentação: a `LONG-300S.pcm` resultam as 36
 * geometrias da ASW6A/C20-X0 (prova em `Asw7aPreviewBlocksReplayTest`).
 *
 * ASW7A2 §2.1 — **porta de fala por bloco** (não muda a geometria): quadro de
 * fala = `dBFS > -48,0 dBFS` (o piso absoluto do limiar adaptativo do
 * segmentador, que é `min(p10+3, -48)`; o `+6 dB` literal reprova a fala
 * baixa do F-BAIXA-46 e o limiar sem o piso aprova o ruído de -50 dBFS do
 * F-SILENCIO — ver `PREREGISTRO-ASW7A2.md` §2). O bloco tem fala quando há
 * corrida contígua de ≥ 12 quadros de fala (240 ms) inteiramente dentro de
 * `[ws, we)`; `hasSpeech=false` ⇒ o bloco vira `NO_SPEECH` sem decode.
 *
 * ASW7D §2 — regras de fala/pausa robustas a ruído (selecionáveis; o default
 * continua a regra ASW7A2 para os testes/controle existentes):
 * - [PreviewBlockSpeechRule.ASW7A2_LEGACY]: a regra acima (controle);
 * - [PreviewBlockSpeechRule.NOISE_RELATIVE]: limiar `p10 + Δ` sem o teto fixo
 *   de −48, com histerese (`dB > p10+Δ+h/2` entra, `dB <= p10+Δ−h/2` sai), o
 *   mesmo estado na porta de fala e na pausa; Δ=8 dB, h=4 dB (ASW7D);
 * - [PreviewBlockSpeechRule.SILERO_VAD]: Silero VAD v6.2.0 por janela de 512
 *   amostras (32 ms), mapeada ao quadro de 20 ms pela última janela terminada
 *   antes do fim do quadro; prob > 0,50 entra, ≤ 0,35 sai, para fala e pausa;
 * - [PreviewBlockSpeechRule.SILERO_GATE_NOISE_PAUSE]: Silero para a porta de
 *   fala do bloco e para o gate de início; o limiar relativo (Δ=8, h=4) fecha
 *   a pausa.
 * Nas regras novas o gate de início só deixa o primeiro bloco decodificado
 * começar depois de 12 quadros de fala contíguos (240 ms); o áudio anterior vira
 * um bloco `NO_SPEECH` sem decode. A pausa mínima das regras novas é 800 ms
 * (declarada no relatório ASW7D; o piso de bloco de 2,0 s permanece).
 *
 * ASW7D2 §3.1 — falha do detector nunca descarta fala: probabilidade `NaN`,
 * exceção do provider ou provider ausente nas regras de Silero por quadro são
 * tratados como **fala** (o quadro entra em fala) e o trecho falho é registrado
 * em [sileroFailureRanges]; o recibo o declara. Mutante: `NaN` como silêncio
 * zera a fala de todo o trecho falho (detectado pelos testes). A célula (e)
 * medida na ASW7D2 não foi eleita (ver relatório); a seleção continua a da
 * ASW7D.
 *
 * Sem Android, sem I/O e sem relógio: a classe é pura e determinística.
 */
class PreviewBlockSegmenter(
    val ceilingSamples: Long = CEILING_MS * 16L,
    val floorSamples: Long = FLOOR_MS * 16L,
    val minPauseSamples: Long = MIN_PAUSE_MS * 16L,
    val rule: PreviewBlockSpeechRule = PreviewBlockSpeechRule.ASW7A2_LEGACY,
    val noiseDeltaDb: Double = DEFAULT_NOISE_DELTA_DB,
    val noiseHysteresisDb: Double = DEFAULT_NOISE_HYSTERESIS_DB,
    val sileroEnter: Float = DEFAULT_SILERO_ENTER,
    val sileroExit: Float = DEFAULT_SILERO_EXIT,
    private val sileroProb: ((Long) -> Float)? = null,
    val startGate: Boolean = rule != PreviewBlockSpeechRule.ASW7A2_LEGACY,
) {
    private val frameSamples: Int = FRAME_SAMPLES
    private val p10Frames: Int = 600
    private val probeFrames: Int = 12
    private val lookbackFrames: Int = (LOOKBACK_MS * 16L / frameSamples).toInt()

    /** Ring de dBFS por índice absoluto de quadro (mantém >20 s para o corte do Parar). */
    private val ring = DoubleArray(lookbackFrames)
    /** Ring do quadro-de-fala (ASW7A2 §2.1) por índice absoluto de quadro. */
    private val speechRing = BooleanArray(lookbackFrames)
    /** ASW7D §2 — ring do quadro quieto (pausa) por índice absoluto de quadro. */
    private val quietRing = BooleanArray(lookbackFrames)
    private var energySpeechState: Boolean = false
    private var sileroSpeechState: Boolean = false
    private var started: Boolean = !startGate
    private var speechRun: Int = 0
    private var speechRunStart: Long = -1L
    private var frameCount: Long = 0L
    private var carry: Int = -1
    private var partial = ShortArray(0)
    private var partialLen: Int = 0

    private var totalSamples: Long = 0L
    private var blockStart: Long = 0L
    private var pauseStart: Long = -1L
    private var closed: MutableList<PreviewBlockWindow> = ArrayList()

    /** Próximo índice de bloco emitido (sequencial). */
    var nextIndex: Int = 0
        private set

    /** Blocos já fechados desde o último `drain`. */
    fun drain(): List<PreviewBlockWindow> {
        if (closed.isEmpty()) return emptyList()
        val out = closed
        closed = ArrayList()
        return out
    }

    /** Amostras consumidas até agora (inclui a cauda ainda sem quadro completo). */
    val samplesConsumed: Long get() = totalSamples

    /** Limpa todo o estado para uma nova sessão. */
    fun reset() {
        frameCount = 0L
        carry = -1
        partial = ShortArray(0)
        partialLen = 0
        totalSamples = 0L
        blockStart = 0L
        pauseStart = -1L
        closed = ArrayList()
        nextIndex = 0
        java.util.Arrays.fill(speechRing, false)
        java.util.Arrays.fill(quietRing, false)
        energySpeechState = false
        sileroSpeechState = false
        sileroFailures.clear()
        started = !startGate
        speechRun = 0
        speechRunStart = -1L
    }

    /**
     * Consome PCM16LE mono 16 kHz e devolve os blocos fechados por pausa ou
     * teto, na ordem. Bytes ímpares são preservados para o próximo pedaço.
     */
    fun feed(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size - offset): List<PreviewBlockWindow> {
        require(offset >= 0 && length >= 0 && offset + length <= pcm.size) { "recorte inválido" }
        var i = offset
        val end = offset + length
        while (i < end) {
            var b = pcm[i++].toInt() and 0xFF
            if (carry >= 0) {
                b = carry or (b shl 8)
                carry = -1
                appendSample(b.toShort())
                continue
            }
            if (i < end) {
                val hi = pcm[i++].toInt() and 0xFF
                appendSample((b or (hi shl 8)).toShort())
            } else {
                carry = b
            }
        }
        return drain()
    }

    /**
     * Fecha o bloco aberto em [totalSamples] (EOF ou Parar). O bloco final tem
     * `close = STOP`/`EOF` conforme [kind] e NÃO recebe pad aqui: o pad de
     * 300 ms do Parar é do decode, não da partição.
     */
    fun finish(totalSamplesOverride: Long? = null, kind: PreviewBlockClose = PreviewBlockClose.EOF): List<PreviewBlockWindow> {
        val total = totalSamplesOverride?.coerceAtMost(totalSamples) ?: totalSamples
        if (!started) {
            // ASW7D §2 — nunca houve fala pela regra escolhida: um único bloco
            // NO_SPEECH cobre o áudio e não gera decode.
            if (total > 0L) {
                emit(0L, total, kind, hasSpeech = false)
                blockStart = total
            }
            return drain()
        }
        if (total > blockStart) {
            emit(blockStart, total, kind)
            blockStart = total
            pauseStart = -1L
        }
        return drain()
    }

    /**
     * Ponto de corte do bloco `[ws, we)` para a regra do Parar: entre os quadros
     * completos cujo início cai em `[ws + floor, ws + maxPrefix]`, escolhe o de
     * menor dBFS (empate: o mais antigo) e devolve a amostra de início do quadro.
     * `null` quando não há quadro candidato coberto pelo ring.
     */
    fun minEnergyCut(
        wsSample: Long,
        weSample: Long,
        maxPrefixSamples: Long,
        minPrefixSamples: Long = floorSamples,
    ): Long? {
        val limitStart = wsSample + minPrefixSamples
        val limitEnd = min(wsSample + maxPrefixSamples, weSample)
        if (limitEnd < limitStart) return null
        val firstFrame = ceilDiv(limitStart, frameSamples.toLong())
        val lastFrame = (limitEnd - frameSamples) / frameSamples
        if (lastFrame < firstFrame) return null
        val oldest = frameCount - lookbackFrames
        var bestFrame = -1L
        var bestDb = Double.NaN
        var k = maxOf(firstFrame, oldest)
        while (k <= lastFrame) {
            val db = ring[ringIndex(k)]
            if (bestFrame < 0L || db < bestDb) {
                bestFrame = k
                bestDb = db
            }
            k++
        }
        return if (bestFrame < 0L) null else bestFrame * frameSamples.toLong()
    }

    /** dBFS do quadro `k` (para prova/telemetria); `NaN` se fora do ring. */
    fun frameDbfs(k: Long): Double = if (k in (frameCount - lookbackFrames) until frameCount) ring[ringIndex(k)] else Double.NaN

    private fun appendSample(sample: Short) {
        if (partialLen == 0 && partial.size < frameSamples) partial = ShortArray(frameSamples)
        partial[partialLen++] = sample
        totalSamples++
        if (partialLen == frameSamples) {
            processFrame(partial)
            partialLen = 0
        }
    }

    private fun processFrame(frame: ShortArray) {
        val i = frameCount
        var sum = 0.0
        for (v in frame) sum += v.toDouble() * v.toDouble()
        val rms = kotlin.math.sqrt(sum / frame.size)
        val db = if (rms <= 0.0) -90.0 else 20.0 * kotlin.math.log10(rms / 32768.0)
        ring[ringIndex(i)] = db
        frameCount = i + 1

        val p10 = p10Of(i)
        val thr = minOf(p10 + 3.0, -48.0)
        val speechFrame: Boolean
        val quietFrame: Boolean
        when (rule) {
            PreviewBlockSpeechRule.ASW7A2_LEGACY -> {
                // ASW7A2 §2.1 — quadro de fala: acima do piso absoluto de -48.
                speechFrame = db > SPEECH_FLOOR_DBFS
                quietFrame = db <= thr
            }
            PreviewBlockSpeechRule.NOISE_RELATIVE -> {
                energySpeechState = nextEnergySpeech(energySpeechState, db, p10)
                speechFrame = energySpeechState
                quietFrame = !energySpeechState
            }
            PreviewBlockSpeechRule.SILERO_VAD -> {
                sileroSpeechState = nextSileroSpeech(sileroSpeechState, i)
                speechFrame = sileroSpeechState
                quietFrame = !sileroSpeechState
            }
            PreviewBlockSpeechRule.SILERO_GATE_NOISE_PAUSE -> {
                energySpeechState = nextEnergySpeech(energySpeechState, db, p10)
                sileroSpeechState = nextSileroSpeech(sileroSpeechState, i)
                speechFrame = sileroSpeechState
                quietFrame = !energySpeechState
            }
        }
        speechRing[ringIndex(i)] = speechFrame
        quietRing[ringIndex(i)] = quietFrame

        val now = (i + 1) * frameSamples
        // ASW7D §2 — gate de início: o primeiro bloco decodificado só começa
        // depois de 12 quadros contíguos de fala; o áudio anterior (ruído de
        // manuseio inicial) vira um bloco NO_SPEECH sem decode.
        if (!started) {
            if (speechFrame) {
                if (speechRun == 0) speechRunStart = i
                speechRun += 1
            } else {
                speechRun = 0
            }
            if (startGate && speechRun >= SPEECH_RUN_FRAMES) {
                val startSample = speechRunStart * frameSamples
                if (startSample > 0L) {
                    emit(0L, startSample, PreviewBlockClose.GATE, hasSpeech = false)
                }
                blockStart = startSample
                started = true
                pauseStart = -1L
                speechRun = 0
            } else {
                return
            }
        }

        val flag = if (rule == PreviewBlockSpeechRule.ASW7A2_LEGACY) {
            pauseConfirmed(i, db, p10, thr)
        } else {
            pauseConfirmedQuiet(i)
        }
        if (!flag) {
            pauseStart = -1L
        } else if (pauseStart < 0L) {
            pauseStart = (i - (probeFrames - 1)) * frameSamples
        }
        if (flag && pauseStart >= blockStart && now - pauseStart >= minPauseSamples &&
            pauseStart - blockStart >= floorSamples
        ) {
            emit(blockStart, pauseStart, PreviewBlockClose.PAUSE)
            blockStart = pauseStart
            pauseStart = -1L
        }
        while (now - blockStart >= ceilingSamples) {
            val b = blockStart + ceilingSamples
            val from = maxOf(blockStart, b - 2L * SAMPLE_RATE)
            val first = ceilDiv(from, frameSamples.toLong())
            val last = b / frameSamples - 1
            val cut = if (last < first) {
                b
            } else {
                var best = first
                var bestDb = ring[ringIndex(first)]
                var k = first + 1
                while (k <= last) {
                    val dbk = ring[ringIndex(k)]
                    if (dbk < bestDb) { best = k; bestDb = dbk }
                    k++
                }
                best * frameSamples.toLong()
            }
            emit(blockStart, cut, PreviewBlockClose.CEILING)
            blockStart = cut
            pauseStart = -1L
        }
    }

    private fun pauseConfirmed(i: Long, currentDb: Double, p10: Double, thr: Double): Boolean {
        if (i < probeFrames - 1) return false
        if (currentDb > thr) return false
        var k = i - (probeFrames - 1)
        while (k <= i) {
            if (ring[ringIndex(k)] > thr) return false
            k++
        }
        return true
    }

    /** ASW7D §2 — pausa confirmada pelos 12 quadros quietos da regra escolhida. */
    private fun pauseConfirmedQuiet(i: Long): Boolean {
        if (i < probeFrames - 1) return false
        if (!quietRing[ringIndex(i)]) return false
        var k = i - (probeFrames - 1)
        while (k <= i) {
            if (!quietRing[ringIndex(k)]) return false
            k++
        }
        return true
    }

    /** ASW7D §2(a) — histerese do limiar relativo ao piso (p10 + Δ). */
    private fun nextEnergySpeech(previous: Boolean, db: Double, p10: Double): Boolean {
        val t = p10 + noiseDeltaDb
        return if (!previous) db > t + noiseHysteresisDb / 2.0
        else db > t - noiseHysteresisDb / 2.0
    }

    /** ASW7D2 §2 — trechos (amostras, fim inclusivo) em que o detector Silero falhou. */
    private val sileroFailures = ArrayList<LongRange>()

    /** ASW7D2 §3.1 — trechos falhos do Silero já vistos (amostras `[inicio, fim]`). */
    fun sileroFailureRanges(): List<LongRange> = sileroFailures.toList()

    /** ASW7D §2 — probabilidade Silero da última janela de 32 ms terminada. */
    private fun nextSileroSpeech(previous: Boolean, frameIndex: Long): Boolean {
        val window = ((frameIndex + 1) * frameSamples / SILERO_WINDOW_SAMPLES) - 1
        if (window < 0L) return false
        // ASW7D §2(b) — o primeiro quadro não tem janela completa e não é falha.
        val provider = sileroProb
        val p: Float? = if (provider == null) null else runCatching { provider(window) }.getOrNull()
        if (p == null || p.isNaN()) {
            // ASW7D2 §3.1 — falha/NaN/provider ausente NUNCA vira silêncio: conta
            // como fala, é decodificado e o trecho fica registrado no recibo.
            recordSileroFailure(frameIndex)
            return true
        }
        return if (!previous) p > sileroEnter else p > sileroExit
    }

    /** ASW7D2 §3.1 — registra o quadro falho, fundindo quadros contíguos. */
    private fun recordSileroFailure(frameIndex: Long) {
        val ws = frameIndex * frameSamples.toLong()
        val we = ws + frameSamples
        val last = sileroFailures.lastOrNull()
        if (last != null && last.last + 1L == ws) {
            sileroFailures[sileroFailures.size - 1] = LongRange(last.first, we - 1L)
        } else {
            sileroFailures.add(LongRange(ws, we - 1L))
        }
    }

    /** Percentil 10 dos últimos até 600 quadros (incluindo `i`). */
    private fun p10Of(i: Long): Double {
        val n = minOf(i + 1, p10Frames.toLong()).toInt()
        val sorted = DoubleArray(n)
        var j = 0
        while (j < n) {
            sorted[j] = ring[ringIndex(i - j)]
            j++
        }
        java.util.Arrays.sort(sorted)
        return sorted[(0.10 * n).toInt()]
    }

    /**
     * ASW7A2 §2.1 — o bloco `[ws, we)` tem fala? Só quadros completos dentro
     * do bloco contam; exige ≥ [SPEECH_RUN_FRAMES] quadros-de-fala contíguos.
     */
    internal fun blockHasSpeech(ws: Long, we: Long): Boolean {
        val limitWe = minOf(we, frameCount * frameSamples.toLong())
        var k = ceilDiv(maxOf(ws, 0L), frameSamples.toLong())
        var run = 0
        while ((k + 1) * frameSamples <= limitWe) {
            if (k >= frameCount - lookbackFrames) {
                if (speechRing[ringIndex(k)]) {
                    run++
                    if (run >= SPEECH_RUN_FRAMES) return true
                } else {
                    run = 0
                }
            } else {
                run = 0
            }
            k++
        }
        return false
    }

    /** Quadro-de-fala já decidido para o quadro `k` (para prova/telemetria). */
    fun isSpeechFrame(k: Long): Boolean =
        k in (frameCount - lookbackFrames) until frameCount && speechRing[ringIndex(k)]

    private fun emit(ws: Long, we: Long, kind: PreviewBlockClose, hasSpeech: Boolean? = null) {
        if (we <= ws) return
        closed.add(
            PreviewBlockWindow(
                nextIndex++, ws, we, kind,
                hasSpeech = hasSpeech ?: blockHasSpeech(ws, we),
            ),
        )
    }

    private fun ringIndex(frame: Long): Int {
        val r = frame % lookbackFrames
        return (if (r < 0) r + lookbackFrames else r).toInt()
    }

    private fun ceilDiv(a: Long, b: Long): Long = if (a <= 0) 0 else (a + b - 1) / b

    companion object {
        const val FRAME_SAMPLES: Int = 320
        const val SAMPLE_RATE: Int = 16_000
        const val MIN_PAUSE_MS: Long = 400L
        const val FLOOR_MS: Long = 2_000L
        const val CEILING_MS: Long = 20_000L
        /** Janela do corte por teto: últimos 2 s antes do teto. */
        const val CEILING_LOOKBACK_MS: Long = 2_000L
        /** Ring de dBFS suficiente para um bloco de 20 s (e o corte do Parar). */
        const val LOOKBACK_MS: Long = 24_000L
        /** ASW7A2 §2.1 — corrida mínima de quadros-de-fala para o bloco ter fala (240 ms). */
        const val SPEECH_RUN_FRAMES: Int = 12
        /** ASW7A2 §2.1 — piso absoluto do quadro-de-fala (dBFS), o mesmo teto do limiar adaptativo. */
        const val SPEECH_FLOOR_DBFS: Double = -48.0
        /** ASW7D §2(a) — Δ e histerese declarados para o limiar relativo ao piso. */
        const val DEFAULT_NOISE_DELTA_DB: Double = 8.0
        const val DEFAULT_NOISE_HYSTERESIS_DB: Double = 4.0
        /** ASW7D §2(b) — Silero VAD v6.2.0: histerese 0,50/0,35 (whisper.cpp usa 0,15). */
        const val DEFAULT_SILERO_ENTER: Float = 0.50f
        const val DEFAULT_SILERO_EXIT: Float = 0.35f
        /** Janela do Silero VAD em 16 kHz (32 ms). */
        const val SILERO_WINDOW_SAMPLES: Int = 512
        /** ASW7D §2 — pausa mínima das regras novas (declarada no relatório). */
        const val MIN_PAUSE_MS_ASW7D: Long = 800L
    }
}

/** ASW7D §2 — regra de fala/pausa do segmentador. */
enum class PreviewBlockSpeechRule {
    /** Regra ASW7A2 (controle): piso fixo −48 e limiar `min(p10+3, −48)`. */
    ASW7A2_LEGACY,
    /** (a) limiar relativo ao ruído: `p10 + Δ`, com histerese; mesmo estado na fala e na pausa. */
    NOISE_RELATIVE,
    /** (b) Silero VAD v6.2.0 por janela de 32 ms, para fala e pausa. */
    SILERO_VAD,
    /** (c) combinação: Silero para a fala (bloco e início), limiar relativo para a pausa. */
    SILERO_GATE_NOISE_PAUSE,
}

/** Tipo de fechamento de um bloco do modo prévia. */
enum class PreviewBlockClose { PAUSE, CEILING, STOP, EOF, SPLIT, GATE }

/** Bloco fechado pelo segmentador: amostras absolutas + causa do fechamento. */
data class PreviewBlockWindow(
    val index: Int,
    val wsSample: Long,
    val weSample: Long,
    val close: PreviewBlockClose,
    /** ASW7A2 §2.1 — resultado da porta de fala do bloco (default true para fixtures antigas). */
    val hasSpeech: Boolean = true,
) {
    val samples: Long get() = weSample - wsSample
    val durationMs: Long get() = samples * 1000L / 16_000L
}
