package br.gov.sp.pcsp.launcher.livestream

import kotlin.math.min

/**
 * ASW7E §2.1 — segmentador CAUSAL do modo "Streaming emulado" (regra única).
 * A ASW7E3 expõe o relógio de fala (`speechMsConsumed`) e `speechFramesIn`
 * para a medida `intervalo_max_tela_com_fala_ms` e para a prévia do bloco aberto.
 *
 * ASW7A §2.2 (controle das 36 geometrias) e ASW7E §2.1 (regra efetiva):
 *
 * - quadros de 320 amostras (20 ms) desde a amostra 0;
 * - dBFS = `20*log10(RMS/32768)`, RMS zero tratado como `-90 dBFS`;
 * - piso = percentil 10 dos últimos até 600 quadros (incluindo o atual), com
 *   índice `int(0.10*N)` em base zero sobre a lista ordenada.
 *
 * Regra efetiva ([PreviewBlockSpeechRule.CORTE_NO_SILENCIO], a de produção):
 * - **pausa por energia relativa:** `T = p10 + 8 dB`, histerese 4 dB
 *   (`dB > T+2` entra em fala, `dB > T−2` continua; sai quando `dB <= T−2`);
 *   quadro quieto = `!fala`; pausa confirmada quando os 12 últimos quadros
 *   (240 ms) são quietos, início no primeiro deles; pausa mínima 800 ms;
 *   piso de bloco 2,0 s; **sem gate de início**;
 * - **teto de 20 s:** ao atingir o teto, procura de trás para frente, nos
 *   últimos 10 s do bloco, a corrida mais recente de ≥ 15 quadros quietos
 *   (300 ms) pelo mesmo estado de energia e corta no início dela; sem essa
 *   corrida, usa o quadro de menor energia dos últimos 2 s (empate: o mais
 *   antigo). Partição contígua e contexto 0;
 * - INT-6C §2 — a energia NÃO dá baixa definitiva em áudio incerto. O
 *   `hasSpeech` da regra efetiva só é falso para **silêncio digital provável**:
 *   todas as amostras de `[ws, we)` são zero, incluindo as que ainda não
 *   formam quadro completo. Todo o resto (mesmo sem contraste de energia)
 *   continua candidato à porta Silero por bloco (`PreviewBlockSpeechGate`),
 *   que decide `NO_SPEECH` sem decodificar; falha/timeout da porta nunca é
 *   `NoSpeech`. `hasSpeechIn`/`speechFramesIn` seguem como indício de energia
 *   para cortes, relógio de fala e o controle legado.
 *
 * A regra [PreviewBlockSpeechRule.ASW7A2_LEGACY] é o controle das 36
 * geometrias da ASW6A/C20-X0 (limiar `min(p10+3, −48)`, pausa 400 ms, teto no
 * quadro de menor energia dos últimos 2 s); ela nunca é selecionável no app.
 *
 * O detector só usa áudio passado e aceita PCM em pedaços de qualquer tamanho
 * (inclusive byte ímpar), como o microfone entrega. Alimentado em pedaços ou de
 * uma vez, produz a MESMA segmentação (prova em `Asw7aPreviewBlocksReplayTest`).
 *
 * Sem Android, sem I/O e sem relógio: a classe é pura e determinística.
 *
 * INT-35 — `lookbackMs` é o tamanho do ring de dBFS/estado (default 24 s, o
 * suficiente para o teto de 20 s do modo prévia). O ao vivo pelo servidor usa
 * teto de 30 s e pede 36 s: a busca do teto (10 s) e a de energia (2 s) são
 * relativas ao ponto do teto, mas `isProvablySilent`/`speechFramesIn` olham o
 * bloco inteiro e precisam de memória para 30 s. O default não muda: o Whisper
 * e os demais modelos locais continuam com os mesmos 24 s.
 */
class PreviewBlockSegmenter(
    val ceilingSamples: Long = CEILING_MS * 16L,
    val floorSamples: Long = FLOOR_MS * 16L,
    val rule: PreviewBlockSpeechRule = PreviewBlockSpeechRule.ASW7A2_LEGACY,
    val minPauseSamples: Long = if (rule == PreviewBlockSpeechRule.ASW7A2_LEGACY) {
        MIN_PAUSE_MS * 16L
    } else {
        MIN_PAUSE_MS_ASW7E * 16L
    },
    val noiseDeltaDb: Double = DEFAULT_NOISE_DELTA_DB,
    val noiseHysteresisDb: Double = DEFAULT_NOISE_HYSTERESIS_DB,
    val lookbackMs: Long = LOOKBACK_MS,
) {
    private val frameSamples: Int = FRAME_SAMPLES
    private val p10Frames: Int = 600
    private val probeFrames: Int = 12
    private val lookbackFrames: Int = (lookbackMs * 16L / frameSamples).toInt()

    init {
        require(lookbackMs >= MIN_LOOKBACK_MS) { "lookbackMs precisa cobrir ao menos $MIN_LOOKBACK_MS ms" }
    }

    /** Ring de dBFS por índice absoluto de quadro (mantém >20 s para o corte do Parar). */
    private val ring = DoubleArray(lookbackFrames)
    /** Ring do quadro-de-fala por índice absoluto de quadro. */
    private val speechRing = BooleanArray(lookbackFrames)
    /** Ring do quadro integralmente zerado (silêncio digital provável). */
    private val zeroRing = BooleanArray(lookbackFrames)
    /** Ring do quadro quieto (pausa/teto) por índice absoluto de quadro. */
    private val quietRing = BooleanArray(lookbackFrames)
    private var energySpeechState: Boolean = false
    private var frameCount: Long = 0L
    private var carry: Int = -1
    private var partial = ShortArray(0)
    private var partialLen: Int = 0

    private var totalSamples: Long = 0L
    private var blockStart: Long = 0L
    private var pauseStart: Long = -1L
    private var closed: MutableList<PreviewBlockWindow> = ArrayList()
    /** ASW7E3 §2.2 — quadros-de-fala já decididos (relógio de fala da tela). */
    @Volatile private var speechFramesTotal: Long = 0L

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

    /**
     * ASW7E4 §2.1 — quadros de energia já processados (um a cada 20 ms de áudio).
     * A sonda de fala da prévia só é pedida quando existe quadro novo desde a
     * última sonda; o relógio de fala (`speechMsConsumed`) não serve para isso
     * porque não avança no silêncio.
     */
    val energyFramesProcessed: Long get() = frameCount

    /**
     * ASW7E3 §2.2 — relógio de FALA: milissegundos de quadros classificados
     * como fala desde o início da sessão. Avança só com fala (nunca com o
     * silêncio), então a diferença entre dois instantes é o tempo de fala entre
     * eles. Usado pela medida `intervalo_max_tela_com_fala_ms`.
     */
    val speechMsConsumed: Long
        get() = speechFramesTotal * FRAME_SAMPLES * 1000L / SAMPLE_RATE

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
        speechFramesTotal = 0L
        nextIndex = 0
        java.util.Arrays.fill(speechRing, false)
        java.util.Arrays.fill(zeroRing, false)
        java.util.Arrays.fill(quietRing, false)
        energySpeechState = false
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
        var allZero = true
        for (v in frame) {
            sum += v.toDouble() * v.toDouble()
            if (v.toInt() != 0) allZero = false
        }
        val rms = kotlin.math.sqrt(sum / frame.size)
        val db = if (rms <= 0.0) -90.0 else 20.0 * kotlin.math.log10(rms / 32768.0)
        ring[ringIndex(i)] = db
        frameCount = i + 1

        val p10 = p10Of(i)
        val speechFrame: Boolean
        val quietFrame: Boolean
        val legacyPause: Boolean
        if (rule == PreviewBlockSpeechRule.ASW7A2_LEGACY) {
            val thr = minOf(p10 + 3.0, -48.0)
            speechFrame = db > SPEECH_FLOOR_DBFS
            quietFrame = db <= thr
            legacyPause = pauseConfirmed(i, db, p10, thr)
        } else {
            energySpeechState = nextEnergySpeech(energySpeechState, db, p10)
            speechFrame = energySpeechState
            quietFrame = !energySpeechState
            legacyPause = false
        }
        speechRing[ringIndex(i)] = speechFrame
        zeroRing[ringIndex(i)] = allZero
        quietRing[ringIndex(i)] = quietFrame
        if (speechFrame) speechFramesTotal += 1L

        val now = (i + 1) * frameSamples
        val flag = if (rule == PreviewBlockSpeechRule.ASW7A2_LEGACY) {
            legacyPause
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
            val cut = if (rule == PreviewBlockSpeechRule.ASW7A2_LEGACY) {
                minEnergyCutInLast2s(blockStart, b) ?: b
            } else {
                ceilingCutAtSilence(blockStart, b)
            }
            emit(blockStart, cut, PreviewBlockClose.CEILING)
            blockStart = cut
            pauseStart = -1L
        }
    }

    /**
     * ASW7E §2.1 — teto pelo último silêncio: procura de trás para frente, nos
     * últimos 10 s do bloco, a corrida mais recente de ≥ 15 quadros quietos
     * (300 ms) pelo mesmo estado de energia; corta no início dela. Sem corrida,
     * cai no quadro de menor energia dos últimos 2 s (regra anterior).
     */
    private fun ceilingCutAtSilence(blockStart: Long, ceilingSample: Long): Long {
        val lastFrame = ceilingSample / frameSamples - 1
        val firstFrame = (ceilingSample - CEILING_QUIET_SEARCH_MS * 16L) / frameSamples
        var run = 0
        var k = lastFrame
        while (k >= firstFrame) {
            if (quietRing[ringIndex(k)]) {
                run++
            } else {
                if (run >= CEILING_QUIET_RUN_FRAMES) return (k + 1) * frameSamples.toLong()
                run = 0
            }
            k--
        }
        return minEnergyCutInLast2s(blockStart, ceilingSample) ?: ceilingSample
    }

    /** ASW7A §2.2 — quadro de menor energia dos últimos 2 s antes do teto (empate: o mais antigo). */
    private fun minEnergyCutInLast2s(blockStart: Long, ceilingSample: Long): Long? {
        val from = maxOf(blockStart, ceilingSample - 2L * SAMPLE_RATE)
        val first = ceilDiv(from, frameSamples.toLong())
        val last = ceilingSample / frameSamples - 1
        if (last < first) return null
        var best = first
        var bestDb = ring[ringIndex(first)]
        var k = first + 1
        while (k <= last) {
            val dbk = ring[ringIndex(k)]
            if (dbk < bestDb) { best = k; bestDb = dbk }
            k++
        }
        return best * frameSamples.toLong()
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

    /** Pausa confirmada pelos 12 quadros quietos da regra escolhida. */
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

    /** Histerese do limiar relativo ao piso (p10 + Δ). */
    private fun nextEnergySpeech(previous: Boolean, db: Double, p10: Double): Boolean {
        val t = p10 + noiseDeltaDb
        return if (!previous) db > t + noiseHysteresisDb / 2.0
        else db > t - noiseHysteresisDb / 2.0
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
     * (Usado pelo controle ASW7A2_LEGACY; a regra efetiva usa [hasSpeechIn].)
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

    /**
     * INT-6B §2 — o bloco `[ws, we)` já tem fala pelo próprio segmentador?
     * Regra efetiva: pelo menos um quadro-de-fala (por
     * [speechFramesIn]) — bloco só de quadros quietos nasce sem fala. Controle
     * ASW7A2_LEGACY mantém [blockHasSpeech] (corrida de 12 quadros) das 36
     * geometrias.
     */
    fun hasSpeechIn(ws: Long, we: Long): Boolean =
        if (rule == PreviewBlockSpeechRule.ASW7A2_LEGACY) blockHasSpeech(ws, we)
        else speechFramesIn(ws, we) > 0

    /** Quadro-de-fala já decidido para o quadro `k` (para prova/telemetria). */
    fun isSpeechFrame(k: Long): Boolean =
        k in (frameCount - lookbackFrames) until frameCount && speechRing[ringIndex(k)]

    /**
     * INT-6C §2 — o trecho `[ws, we)` é **silêncio digital provável**?
     *
     * Só devolve `true` quando TODAS as amostras do trecho são zero e o
     * trecho está inteiramente dentro do que foi observado (ring + quadro
     * parcial em formação). Amostras não nulas fora do último quadro completo
     * contam. Qualquer dúvida — trecho fora do ring, não observado, parcial —
     * devolve `false`: a única resposta segura é "pode haver fala".
     */
    fun isProvablySilent(ws: Long, we: Long): Boolean {
        if (we <= ws || ws < 0L || we > totalSamples) return false
        val firstFrame = ws / frameSamples
        val lastFrame = (we - 1L) / frameSamples
        val oldest = frameCount - lookbackFrames
        if (firstFrame < oldest.coerceAtLeast(0L)) return false
        var k = firstFrame
        while (k <= lastFrame) {
            if (k < frameCount) {
                if (!zeroRing[ringIndex(k)]) return false
            } else if (k == frameCount) {
                // Quadro em formação: olha exatamente as amostras do trecho.
                val need = minOf(frameSamples.toLong(), we - k * frameSamples).toInt()
                if (need <= 0) return false
                if (partialLen < need) return false
                var j = 0
                while (j < need) {
                    if (partial[j].toInt() != 0) return false
                    j++
                }
            } else {
                return false
            }
            k++
        }
        return true
    }

    /**
     * ASW7E3 §2.1 — quantos quadros-de-fala (de 20 ms cada) existem no trecho
     * `[wsSample, weSample)`. Só quadros completos dentro do trecho contam e só
     * o que ainda está no ring (24 s > teto de 20 s do bloco) é observável.
     */
    fun speechFramesIn(wsSample: Long, weSample: Long): Int {
        if (weSample <= wsSample) return 0
        val first = ceilDiv(maxOf(wsSample, 0L), frameSamples.toLong())
        val last = weSample / frameSamples - 1
        val oldest = frameCount - lookbackFrames
        var k = maxOf(first, oldest)
        var count = 0
        while (k <= last && k < frameCount) {
            if (speechRing[ringIndex(k)]) count++
            k++
        }
        return count
    }

    private fun emit(ws: Long, we: Long, kind: PreviewBlockClose, hasSpeech: Boolean? = null) {
        if (we <= ws) return
        // INT-6C §2 — regra efetiva: só silêncio digital provável dispensa a
        // porta/motor. O controle legado mantém a classificação de energia.
        val speech = when {
            hasSpeech != null -> hasSpeech
            rule == PreviewBlockSpeechRule.ASW7A2_LEGACY -> hasSpeechIn(ws, we)
            else -> !isProvablySilent(ws, we)
        }
        closed.add(PreviewBlockWindow(nextIndex++, ws, we, kind, hasSpeech = speech))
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
        /** Janela do corte por teto da regra ASW7A2 (últimos 2 s antes do teto). */
        const val CEILING_LOOKBACK_MS: Long = 2_000L
        /** Ring de dBFS suficiente para um bloco de 20 s (e o corte do Parar). */
        const val LOOKBACK_MS: Long = 24_000L
        /** Menor ring aceito: cobre o teto de 20 s e a busca de 2 s do teto. */
        const val MIN_LOOKBACK_MS: Long = 22_000L
        /** ASW7A2 §2.1 — corrida mínima de quadros-de-fala para o bloco ter fala (240 ms). */
        const val SPEECH_RUN_FRAMES: Int = 12
        /** ASW7A2 §2.1 — piso absoluto do quadro-de-fala (dBFS), o mesmo teto do limiar adaptativo. */
        const val SPEECH_FLOOR_DBFS: Double = -48.0
        /** ASW7E §2.1 — Δ e histerese da pausa por energia relativa. */
        const val DEFAULT_NOISE_DELTA_DB: Double = 8.0
        const val DEFAULT_NOISE_HYSTERESIS_DB: Double = 4.0
        /** ASW7E §2.1 — pausa mínima das regras de energia (a efetiva). */
        const val MIN_PAUSE_MS_ASW7E: Long = 800L
        /** ASW7E §2.1 — teto: procura de silêncio nos últimos 10 s e corrida mínima de 15 quadros (300 ms). */
        const val CEILING_QUIET_SEARCH_MS: Long = 10_000L
        const val CEILING_QUIET_RUN_FRAMES: Int = 15
    }
}

/** ASW7E §2.1 — regra de fala/pausa do segmentador. */
enum class PreviewBlockSpeechRule {
    /** Regra ASW7A2 (controle das 36 geometrias): piso fixo −48 e limiar `min(p10+3, −48)`; nunca selecionável no app. */
    ASW7A2_LEGACY,
    /** Regra efetiva do Streaming emulado (ASW7D2 célula e + teto com corte no silêncio): pausa por energia e porta Silero por bloco. */
    CORTE_NO_SILENCIO,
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
