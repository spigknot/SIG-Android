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
 * Sem Android, sem I/O e sem relógio: a classe é pura e determinística.
 */
class PreviewBlockSegmenter(
    val ceilingSamples: Long = CEILING_MS * 16L,
    val floorSamples: Long = FLOOR_MS * 16L,
    val minPauseSamples: Long = MIN_PAUSE_MS * 16L,
) {
    private val frameSamples: Int = FRAME_SAMPLES
    private val p10Frames: Int = 600
    private val probeFrames: Int = 12
    private val lookbackFrames: Int = (LOOKBACK_MS * 16L / frameSamples).toInt()

    /** Ring de dBFS por índice absoluto de quadro (mantém >20 s para o corte do Parar). */
    private val ring = DoubleArray(lookbackFrames)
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
        for (v in frame) sum += v.toDouble() * v.toDouble()
        val rms = kotlin.math.sqrt(sum / frame.size)
        val db = if (rms <= 0.0) -90.0 else 20.0 * kotlin.math.log10(rms / 32768.0)
        ring[ringIndex(i)] = db
        frameCount = i + 1

        val now = (i + 1) * frameSamples
        val flag = pauseConfirmed(i, db)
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

    private fun pauseConfirmed(i: Long, currentDb: Double): Boolean {
        if (i < probeFrames - 1) return false
        // Percentil 10 dos últimos até 600 quadros (incluindo i).
        val n = minOf(i + 1, p10Frames.toLong()).toInt()
        val sorted = DoubleArray(n)
        var j = 0
        while (j < n) {
            sorted[j] = ring[ringIndex(i - j)]
            j++
        }
        java.util.Arrays.sort(sorted)
        val p10 = sorted[(0.10 * n).toInt()]
        val thr = min(p10 + 3.0, -48.0)
        if (currentDb > thr) return false
        var k = i - (probeFrames - 1)
        while (k <= i) {
            if (ring[ringIndex(k)] > thr) return false
            k++
        }
        return true
    }

    private fun emit(ws: Long, we: Long, kind: PreviewBlockClose) {
        if (we <= ws) return
        closed.add(PreviewBlockWindow(nextIndex++, ws, we, kind))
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
    }
}

/** Tipo de fechamento de um bloco do modo prévia. */
enum class PreviewBlockClose { PAUSE, CEILING, STOP, EOF, SPLIT }

/** Bloco fechado pelo segmentador: amostras absolutas + causa do fechamento. */
data class PreviewBlockWindow(
    val index: Int,
    val wsSample: Long,
    val weSample: Long,
    val close: PreviewBlockClose,
) {
    val samples: Long get() = weSample - wsSample
    val durationMs: Long get() = samples * 1000L / 16_000L
}
