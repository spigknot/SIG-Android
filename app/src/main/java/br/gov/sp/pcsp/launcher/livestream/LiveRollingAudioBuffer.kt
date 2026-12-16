/*
 * PORTE ASW4 - copia VERBATIM (contabilidade PCM (Pcm/RingBuffer/Spool/CoverageLedger/Governor)).
 * Origem normativa: docs/especialista/whisper/testes/evidencias/asw3g-guarda-loop-porte-20261216/fontes/core-fix2/PcmAccounting.kt
 * SHA-256 da origem: 5A53F4E0899666DE46846F0D1F112D2FD1B9CDE219982DE400A8D8132ED45D67
 * Unica diferenca em relacao a origem: este cabecalho e a linha package (app/livestream).
 * Nenhum limiar, regra ou ordem de decisao foi alterado no porte.
 */
package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW1 (isolado, JVM puro) -- contabilidade PCM mono 16 kHz S16.
 *
 * Correcao dimensional demonstrada na ASW1: PCM S16 mono usa
 * 2 bytes/amostra (logo 32 bytes/ms a 16 kHz). O runner ASW0B
 * (linhas 769-770 e 783) multiplicava diferencas em amostras por 32,
 * inflando ring/spool 16x. Este arquivo guarda as duas formulas
 * (legada, so para reproducao comparativa, e corrigida, unica usada
 * pelo prototipo) e deixa a discrepancia auditavel por teste.
 */
object Pcm {
    const val SAMPLE_RATE_HZ: Long = 16_000L
    const val BYTES_PER_SAMPLE: Long = 2L // S16 mono
    const val SAMPLES_PER_MS: Long = 16L
    const val BYTES_PER_MS: Long = BYTES_PER_SAMPLE * SAMPLES_PER_MS // 32 B/ms (NAO por amostra)
    const val RING_SECONDS: Long = 30L
    const val RING_BYTES: Long = RING_SECONDS * SAMPLE_RATE_HZ * BYTES_PER_SAMPLE // 960_000
    const val SPOOL_CAP_BYTES: Long = 256L * 1024L * 1024L // 256 MiB

    fun bytesForSamples(samples: Long): Long = samples * BYTES_PER_SAMPLE
    fun samplesForBytes(bytes: Long): Long = bytes / BYTES_PER_SAMPLE
    fun incompleteBytes(bytes: Long): Long = bytes - samplesForBytes(bytes) * BYTES_PER_SAMPLE
    fun bytesForMs(ms: Long): Long = ms * BYTES_PER_MS
    fun bytesForSeconds(s: Long): Long = bytesForMs(s * 1000L)

    /** Formula legada ASW0B (amostras x 32): errada dimensionalmente; reproducao apenas. */
    fun legacyBytesForSamples(samples: Long): Long = samples * 32L

    /** Converte bytes perdidos em amostras perdidas. Legado ASW0B usava //32; corrigido //2. */
    fun lostSamplesFromBytes(bytes: Long, legacyDiv32: Boolean): Long =
        if (legacyDiv32) bytes / 32L else bytes / BYTES_PER_SAMPLE

    fun mbDecimal(bytes: Long): Double = bytes / 1_000_000.0
    fun mib(bytes: Long): Double = bytes / 1_048_576.0
}

/** Buffer circular limitado (30 s / 960.000 B) com contagem do que sai pela frente. */
class RingBuffer(val capacityBytes: Long = Pcm.RING_BYTES) {
    private val buf = ByteArray(capacityBytes.toInt())
    var writePos: Long = 0L; private set // total ja escrito (bytes completos de amostra)

    /** Bytes ja empurrados para fora da janela rolante (nunca contam como retidos). */
    val overwrittenBytes: Long get() = maxOf(0L, writePos - capacityBytes)

    fun write(bytes: ByteArray): Long {
        val complete = bytes.size.toLong() - Pcm.incompleteBytes(bytes.size.toLong())
        if (complete <= 0L) return 0L
        val cap = capacityBytes
        val start = (writePos % cap).toInt()
        var first = minOf(complete, cap - start).toInt()
        bytes.copyInto(buf, start, 0, first)
        var off = first
        while (off < complete) {
            first = minOf(complete - off, cap).toInt()
            bytes.copyInto(buf, 0, off, off + first)
            off += first
        }
        writePos += complete
        return complete
    }

    fun occupancyBytes(): Long = minOf(writePos, capacityBytes)
    fun occupancySamples(): Long = Pcm.samplesForBytes(occupancyBytes())

    /** Leitura por faixa de amostra absoluta [fromSample, toSample) dentro do que ainda esta retido. */
    fun readRange(fromSample: Long, toSample: Long): ByteArray {
        require(toSample >= fromSample)
        val retainedFrom = writePos / Pcm.BYTES_PER_SAMPLE - occupancySamples()
        val a = maxOf(fromSample, retainedFrom)
        val b = minOf(toSample, writePos / Pcm.BYTES_PER_SAMPLE)
        if (b <= a) return ByteArray(0)
        val out = ByteArray(((b - a) * Pcm.BYTES_PER_SAMPLE).toInt())
        var done = 0L
        var s = a
        while (s < b) {
            val bytePos = (s * Pcm.BYTES_PER_SAMPLE) % capacityBytes
            val chunk = minOf(b - s, (capacityBytes - bytePos) / Pcm.BYTES_PER_SAMPLE)
            val srcOff = bytePos.toInt()
            val dstOff = (done * Pcm.BYTES_PER_SAMPLE).toInt()
            val n = (chunk * Pcm.BYTES_PER_SAMPLE).toInt()
            buf.copyInto(out, dstOff, srcOff, srcOff + n)
            done += chunk; s += chunk
        }
        return out
    }
}

/** Spool limitado com falha injetavel. Perda/saturacao sao contabilizadas, nunca silenciosas. */
class Spool(val capBytes: Long = Pcm.SPOOL_CAP_BYTES, val legacyDiv32: Boolean = false) {
    var bytes: Long = 0L; private set
    var lostSamples: Long = 0L; private set
    var ioFailed: Boolean = false; private set
    var ioOk: Boolean = true // falha injetavel pelos testes

    /** Retorna bytes aceitos. */
    fun add(nbytes: Long): Long {
        if (!ioOk) {
            ioFailed = true
            lostSamples += Pcm.lostSamplesFromBytes(nbytes, legacyDiv32)
            return 0L
        }
        val room = maxOf(0L, capBytes - bytes)
        val ok = minOf(nbytes, room)
        if (ok < nbytes) lostSamples += Pcm.lostSamplesFromBytes(nbytes - ok, legacyDiv32)
        bytes += ok
        return ok
    }

    fun drain(nbytes: Long) { bytes = maxOf(0L, bytes - nbytes) }
}

/** Ledger de cobertura PCM: intervalos [inicio,fim) em amostras, capturado x analisado. */
class CoverageLedger {
    val analysed = mutableListOf<LongRange>()

    fun addAnalysed(startSample: Long, endSample: Long) {
        if (endSample > startSample) analysed.add(startSample until endSample)
    }

    fun merged(): List<LongRange> {
        val sorted = analysed.sortedBy { it.first }
        val out = mutableListOf<LongRange>()
        for (r in sorted) {
            val last = out.lastOrNull()
            if (last != null && r.first <= last.last) {
                if (r.last > last.last) out[out.lastIndex] = last.first..r.last
            } else out.add(r)
        }
        return out
    }

    fun unionSamples(): Long = merged().sumOf { it.last - it.first + 1 }

    /** Amostras analisadas repetidas: soma dos intervalos menos a uniao (contexto repetido). */
    fun repeatedSamples(): Long =
        analysed.sumOf { it.last - it.first + 1 } - unionSamples()

    fun gaps(fromSample: Long, toSample: Long): List<LongRange> {
        val out = mutableListOf<LongRange>()
        var cur = fromSample
        for (r in merged()) {
            if (r.last <= fromSample) continue
            if (r.first > toSample) break
            if (r.first > cur) out.add(cur until minOf(r.first, toSample))
            cur = maxOf(cur, r.last + 1)
            if (cur >= toSample) break
        }
        if (cur < toSample) out.add(cur until toSample)
        return out.filter { it.first < it.last }
    }

    /** Razao de cobertura de [a,b): fracao coberta pela uniao analisada. */
    fun coverageRatio(a: Long, b: Long): Double {
        if (b <= a) return 1.0
        var covered = 0L
        for (r in merged()) {
            val s = maxOf(a, r.first); val e = minOf(b, r.last + 1)
            if (e > s) covered += e - s
        }
        return covered.toDouble() / (b - a).toDouble()
    }
}

/** Relogio virtual deterministico (segundos como Double de monte, amostras como Long). */
class VirtualClock(var nowS: Double = 0.0) {
    fun advance(dtS: Double) { nowS += dtS }
}

/** Governador autorregulado: passo = clamp(max(1s, 1.25*TdecHat), 1, 3.5) s. */
object Governor {
    fun stepSeconds(tdecHatS: Double): Double = minOf(3.5, maxOf(1.0, 1.25 * tdecHatS))
    fun updateHat(oldHat: Double, measuredS: Double): Double = 0.35 * measuredS + 0.65 * oldHat
}
