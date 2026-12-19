package br.gov.sp.pcsp.launcher.livestream

import java.io.File
import java.io.RandomAccessFile

/**
 * ASW5G §2.1 — limpeza dos spools órfãos do caminho ao vivo.
 *
 * O spool em arquivo do ASW5F (`PcmSpoolFile`) é um temporário do `cacheDir`
 * com nome `sig-live-pcm-<n>.bin`. O fecho e o cancelamento apagam o arquivo,
 * mas a morte do processo (crash) deixa o arquivo órfão com PCM de ocorrência.
 * A varredura apaga **somente** arquivos cujo nome casa o padrão exclusivo do
 * spool — nunca outros arquivos de cache, subdiretórios ou nomes parecidos.
 * Devolve os nomes removidos e as falhas para a telemetria do chamador.
 */
object LiveSpoolOrphans {
    const val PREFIX = "sig-live-pcm-"
    const val SUFFIX = ".bin"
    private val NAME = Regex("^sig-live-pcm-[0-9]+\\.bin$")

    data class Sweep(val removed: List<String>, val failed: List<String>)

    fun isSpoolName(name: String): Boolean = NAME.matches(name)

    fun sweep(directory: File?): Sweep {
        if (directory == null || !directory.isDirectory) return Sweep(emptyList(), emptyList())
        val removed = ArrayList<String>()
        val failed = ArrayList<String>()
        val files = directory.listFiles() ?: return Sweep(emptyList(), emptyList())
        for (f in files) {
            if (!f.isFile || !isSpoolName(f.name)) continue
            if (f.delete()) removed.add(f.name) else failed.add(f.name)
        }
        return Sweep(removed.sorted(), failed.sorted())
    }
}

/**
 * ASW5F §1 — spool de PCM16 em **arquivo** para o que já saiu do anel de 30 s.
 *
 * O anel continua com 30 s (960.000 B, ASW1ZB). A agenda pede janelas de até
 * 32 s (catch-up/teto adiado) e a passada final pode chegar ao mesmo teto; com
 * só o anel a janela saía parcial e o `LivePcmWindowGate` a recusava (áudio
 * descoberto, terminal `ERROR`). Este spool guarda, em ordem absoluta de
 * amostras, o trecho expulso do anel (os bytes são capturados ANTES da
 * sobrescrita), até o teto de [capacityBytes] (o mesmo 256 MiB declarado pelo
 * `Spool` de contrato). A memória do processo não cresce: só o anel (960 KB) e
 * o buffer de uma escrita ficam em RAM.
 *
 * Perda é sempre contada: saturação do teto, falha de I/O (`ioOk=false`) ou
 * leitura incompleta viram `lostSamples`/`audioCompleto=false` — nunca silêncio.
 */
internal class PcmSpoolFile(
    private val capacityBytes: Long = Pcm.SPOOL_CAP_BYTES,
    private val directory: File? = null,
) {
    /** Falha de I/O injetável pelos testes. */
    var ioOk: Boolean = true

    private var raf: RandomAccessFile? = null
    private var file: File? = null
    private var baseSample: Long = 0L
    private var stored: Long = 0L

    /** Amostras descartadas por saturação, lacuna ou falha de I/O. */
    var lostSamples: Long = 0L
        private set

    var ioFailed: Boolean = false
        private set

    val storedSamples: Long get() = stored
    val retainedFromSample: Long get() = baseSample
    val retainedToSample: Long get() = baseSample + stored

    fun covers(fromSample: Long, toSample: Long): Boolean =
        stored > 0L && fromSample >= baseSample && toSample <= baseSample + stored

    /** Anexa [bytes] (PCM16 completa) a partir da amostra absoluta [fromSample]. */
    fun append(fromSample: Long, bytes: ByteArray): Long {
        val samples = bytes.size.toLong() / Pcm.BYTES_PER_SAMPLE
        if (samples <= 0L) return 0L
        if (!ioOk) {
            ioFailed = true
            lostSamples += samples
            return 0L
        }
        try {
            if (raf == null) {
                val f = File.createTempFile(LiveSpoolOrphans.PREFIX, LiveSpoolOrphans.SUFFIX, directory)
                f.deleteOnExit()
                file = f
                raf = RandomAccessFile(f, "rw")
                baseSample = fromSample
            }
            if (fromSample != baseSample + stored) {
                // Só há caminho contíguo normal; qualquer lacuna é contada e o
                // arquivo recomeça a partir do trecho atual para não misturar
                // áudios em posições erradas.
                val esperado = baseSample + stored
                if (fromSample > esperado) lostSamples += fromSample - esperado
                raf!!.setLength(0L)
                baseSample = fromSample
                stored = 0L
            }
            val room = (capacityBytes / Pcm.BYTES_PER_SAMPLE - stored).coerceAtLeast(0L)
            val take = minOf(samples, room)
            if (take < samples) lostSamples += samples - take
            if (take > 0L) {
                raf!!.seek(stored * Pcm.BYTES_PER_SAMPLE)
                raf!!.write(bytes, 0, (take * Pcm.BYTES_PER_SAMPLE).toInt())
                stored += take
            }
            return take
        } catch (_: Throwable) {
            ioFailed = true
            lostSamples += samples
            return 0L
        }
    }

    /** Leitura de [fromSample, toSample) dentro do que está retido; vazio se faltar. */
    fun readRange(fromSample: Long, toSample: Long): ByteArray {
        if (toSample <= fromSample || stored <= 0L) return ByteArray(0)
        val a = maxOf(fromSample, baseSample)
        val b = minOf(toSample, baseSample + stored)
        if (b <= a) return ByteArray(0)
        if (!ioOk) {
            ioFailed = true
            return ByteArray(0)
        }
        return try {
            val out = ByteArray(((b - a) * Pcm.BYTES_PER_SAMPLE).toInt())
            raf!!.seek((a - baseSample) * Pcm.BYTES_PER_SAMPLE)
            raf!!.readFully(out)
            out
        } catch (_: Throwable) {
            ioFailed = true
            ByteArray(0)
        }
    }

    fun close() {
        runCatching { raf?.close() }
        raf = null
        runCatching { file?.delete() }
        file = null
    }
}

/**
 * ASW5E §2.2 — leitura de uma janela PCM com o que foi pedido, o que foi
 * entregue e a origem. A partir da ASW5F a janela combina o **anel** (parte
 * recente) e o **spool** em arquivo (parte que já saiu do anel); [audioCompleto]
 * é falso somente quando há perda real (I/O/saturação) ou o fim ainda não foi
 * capturado.
 */
data class LivePcmWindowRead(
    val bytes: ByteArray,
    val requestedBytes: Long,
    val deliveredBytes: Long,
    val requestedSamples: Long,
    val deliveredSamples: Long,
    val padSamples: Long,
    val origin: String,
    val alignment: String,
    val audioCompleto: Boolean,
    val retainedFromSample: Long,
    val retainedToSample: Long,
) {
    val missingSamples: Long get() = maxOf(0L, requestedSamples - deliveredSamples)
    val missingBytes: Long get() = maxOf(0L, requestedBytes - deliveredBytes)
}

/**
 * ASW5E §2.2 / ASW5F §1 — porta do PCM para o decodificador. Janela não
 * inteiramente retida (falha real de I/O/saturação), vazia ou com alinhamento
 * ímpar é **recusada antes do motor**: antes, o ORT recebia o trecho curto e
 * lançava "PCM16 mono incompleto" (ou pior, decodificava PCM parcial
 * silenciosamente). A mensagem carrega pedido, entregue, origem, alinhamento e
 * amostras faltantes.
 */
object LivePcmWindowGate {
    fun usable(read: LivePcmWindowRead): Boolean =
        read.audioCompleto && read.bytes.isNotEmpty() && read.alignment == "par"

    fun failureMessage(read: LivePcmWindowRead): String =
        "janela PCM indisponivel: pedido=${read.requestedBytes}B entregue=${read.deliveredBytes}B " +
            "origem=${read.origin} alinhamento=${read.alignment} faltando=${read.missingSamples} amostras"
}

/**
 * ASW4/ASW5F — `LiveRollingAudioBuffer`: o buffer rolante de PCM do contrato,
 * como seam puro e testável.
 *
 * Reúne, com os mesmos números da linha PC:
 * - **anel** de 30 s (960.000 B, S16 mono 16 kHz) que nunca conta como retido o
 *   que já saiu pela frente (`RingBuffer.overwrittenBytes`);
 * - **spool** contábil de excedente ([Spool]) e o **spool em arquivo**
 *   ([PcmSpoolFile]) que retém o que saiu do anel, até 256 MiB de teto
 *   declarado; a saturação ou falha de I/O vira amostra perdida contada;
 * - **ledger de cobertura**: intervalos analisados, união, repetição e lacunas
 *   (`CoverageLedger`), que alimenta `coverageGaps` do recibo.
 *
 * A regra é a da ASW1ZB: perda de PCM é terminal honesto (`ERROR` no núcleo),
 * e a passada final vai até `finalAudioEndSample` + 300 ms de silêncio digital
 * sem descartar áudio capturado (C1 da ASW3F).
 *
 * Agnóstico ao motor e ao Android: o chamador entrega bytes PCM16 e amostras
 * absolutas; nada aqui conhece microfone, Activity ou JNI.
 */
class LiveRollingAudioBuffer(
    ringCapacityBytes: Long = Pcm.RING_BYTES,
    spoolCapacityBytes: Long = Pcm.SPOOL_CAP_BYTES,
    /** Diretório do spool em arquivo (no app, `cacheDir`; testes: tmpdir). */
    spoolDir: File? = null,
) {
    /** Anel de 30 s (960.000 B por desenho da ASW1ZB). */
    val ring = RingBuffer(ringCapacityBytes)

    /** Spool de excedente com falha injetável e perda contada (contrato). */
    val spool = Spool(spoolCapacityBytes)

    /** Cobertura capturada × analisada. */
    val coverage = CoverageLedger()

    /** ASW5F §1 — spool em arquivo do trecho que já saiu do anel. */
    internal val historico = PcmSpoolFile(spoolCapacityBytes, spoolDir)

    /**
     * Escreve PCM16 little-endian completo (bytes incompletos de amostra são
     * descartados). Antes da sobrescrita no anel, o trecho que sai pela frente
     * é copiado para o spool em arquivo.
     */
    @Synchronized
    fun writePcm16(bytes: ByteArray): Long {
        val complete = bytes.size.toLong() - Pcm.incompleteBytes(bytes.size.toLong())
        if (complete <= 0L) return 0L
        val capSamples = ring.capacityBytes / Pcm.BYTES_PER_SAMPLE
        val oldWritten = ring.writePos / Pcm.BYTES_PER_SAMPLE
        val oldFrom = maxOf(0L, oldWritten - capSamples)
        val newWritten = oldWritten + complete / Pcm.BYTES_PER_SAMPLE
        val newFrom = maxOf(0L, newWritten - capSamples)
        if (newFrom > oldFrom) {
            val n = (newFrom - oldFrom).toInt()
            val expulso = ByteArray(n * Pcm.BYTES_PER_SAMPLE.toInt())
            var cursor = oldFrom
            if (cursor < oldWritten) {
                val ringEnd = minOf(oldWritten, newFrom)
                val doAnel = ring.readRange(cursor, ringEnd)
                doAnel.copyInto(expulso, 0)
                cursor = ringEnd
            }
            if (cursor < newFrom) {
                val di = ((cursor - oldWritten) * Pcm.BYTES_PER_SAMPLE).toInt()
                val fi = ((newFrom - oldWritten) * Pcm.BYTES_PER_SAMPLE).toInt()
                bytes.copyInto(expulso, ((cursor - oldFrom) * Pcm.BYTES_PER_SAMPLE).toInt(), di, fi)
            }
            historico.append(oldFrom, expulso)
        }
        return ring.write(bytes)
    }

    /** Amostras ainda retidas no anel. */
    fun retainedSamples(): Long = ring.occupancySamples()

    /** Escrita direta no anel para testes ANTIGOS do próprio anel (sem spool). */
    @Synchronized
    fun writeRingOnlyForTest(bytes: ByteArray): Long = ring.write(bytes)

    /**
     * Leitura combinada anel+spool. Quando o intervalo está inteiro no anel
     * usa o anel; quando sai dele usa o spool em arquivo (parte antiga) e o
     * anel (parte recente). Em perda real devolve o que existe sem inventar.
     */
    @Synchronized
    fun readRange(fromSample: Long, toSample: Long): ByteArray {
        val leitura = readComplete(fromSample, toSample)
        if (leitura != null) return leitura.first
        // Perda real: devolve o trecho contíguo mais recente disponível no anel.
        val written = ring.writePos / Pcm.BYTES_PER_SAMPLE
        val ringFrom = written - ring.occupancySamples()
        val a = maxOf(fromSample, ringFrom)
        val b = minOf(toSample, written)
        if (b <= a) return ByteArray(0)
        return ring.readRange(a, b)
    }

    /**
     * @return bytes e origem (`anel`, `spool` ou `anel+spool`) quando o
     * intervalo `[from, to)` está inteiro; `null` quando há perda real.
     */
    private fun readComplete(fromSample: Long, toSample: Long): Pair<ByteArray, String>? {
        if (toSample <= fromSample) return ByteArray(0) to "anel"
        val written = ring.writePos / Pcm.BYTES_PER_SAMPLE
        if (toSample > written) return null
        val ringFrom = written - ring.occupancySamples()
        val noAnel = fromSample >= ringFrom && toSample <= written
        if (noAnel) return ring.readRange(fromSample, toSample) to "anel"
        if (historico.covers(fromSample, toSample)) {
            return historico.readRange(fromSample, toSample) to "spool"
        }
        // Trecho que cruza a fronteira anel/spool: histórico até ringFrom, anel depois.
        if (fromSample < ringFrom && toSample > ringFrom &&
            historico.covers(fromSample, ringFrom)
        ) {
            val antigo = historico.readRange(fromSample, ringFrom)
            val recente = ring.readRange(ringFrom, toSample)
            val out = ByteArray(antigo.size + recente.size)
            antigo.copyInto(out, 0)
            recente.copyInto(out, antigo.size)
            return out to "anel+spool"
        }
        return null
    }

    /**
     * ASW5F §1 — leitura com proveniência e completude. A janela é lida
     * inteira combinando anel e spool. A perda honesta só aparece com falha
     * real de I/O/saturação ou fim ainda não capturado; o silêncio do pad é
     * acrescentado depois e não esconde áudio faltante.
     */
    @Synchronized
    fun readWindow(fromSample: Long, toSample: Long, padSamples: Long = 0L): LivePcmWindowRead {
        val reqSamples = maxOf(0L, toSample - fromSample)
        val leitura = readComplete(fromSample, toSample)
        val written = ring.writePos / Pcm.BYTES_PER_SAMPLE
        val ringFrom = written - ring.occupancySamples()
        val audio: ByteArray = leitura?.first ?: run {
            val a = maxOf(fromSample, ringFrom)
            val b = minOf(toSample, written)
            if (b > a) ring.readRange(a, b) else ByteArray(0)
        }
        val deliveredSamples = audio.size.toLong() / Pcm.BYTES_PER_SAMPLE
        val pad = maxOf(0L, padSamples)
        val padBytes = (pad * Pcm.BYTES_PER_SAMPLE).toInt()
        val bytes = if (padBytes == 0) audio else audio.copyOf(audio.size + padBytes)
        val retainedFrom = if (historico.storedSamples > 0L && historico.retainedToSample >= ringFrom) {
            historico.retainedFromSample
        } else ringFrom
        val audioCompleto = reqSamples > 0L && leitura != null &&
            deliveredSamples == reqSamples && toSample <= written &&
            fromSample >= retainedFrom
        return LivePcmWindowRead(
            bytes = bytes,
            requestedBytes = (reqSamples + pad) * Pcm.BYTES_PER_SAMPLE,
            deliveredBytes = bytes.size.toLong(),
            requestedSamples = reqSamples + pad,
            deliveredSamples = deliveredSamples + pad,
            padSamples = pad,
            origin = leitura?.second ?: "anel",
            alignment = if (bytes.size % 2 == 0) "par" else "impar",
            audioCompleto = audioCompleto,
            retainedFromSample = retainedFrom,
            retainedToSample = written,
        )
    }

    /** Registra um trecho analisado (cobertura) na mesma unidade do contrato. */
    fun addAnalysed(startSample: Long, endSample: Long) = this.coverage.addAnalysed(startSample, endSample)

    /** Lacunas de cobertura em `[fromSample, toSample)`. */
    fun coverageGaps(fromSample: Long, toSample: Long): List<LongRange> =
        this.coverage.gaps(fromSample, toSample)

    /** Amostras analisadas repetidas (contexto sobreposto entre janelas). */
    fun repeatedSamples(): Long = this.coverage.repeatedSamples()

    /** Fim da passada final: áudio capturado + 300 ms de silêncio digital (C1). */
    fun finalDecodeEndSample(finalAudioEndSample: Long): Long =
        finalAudioEndSample + Contract.STOP_TAIL_PAD_MS * Pcm.SAMPLES_PER_MS

    /** Empurra excedente para o spool contábil; amostras perdidas ficam contadas. */
    fun spoolExcess(bytes: Long): Long = this.spool.add(bytes)

    /** Drena o spool contábil depois de confirmado. */
    fun drainSpool(bytes: Long) = this.spool.drain(bytes)

    /** Perda total contabilizada (spool contábil + spool em arquivo). */
    fun lostSamples(): Long = this.spool.lostSamples + this.historico.lostSamples

    /**
     * ASW6A §5.4 — amostras ainda PENDENTES (não analisadas) dentro do histórico
     * em arquivo. O histórico guarda o que saiu do anel; o que já foi coberto
     * pelo ledger de análise não é pendência. O contador legado `spool.bytes`
     * não é usado em produção.
     */
    fun pendingHistorySamples(): Long {
        val from = historico.retainedFromSample
        val to = historico.retainedToSample
        if (to <= from) return 0L
        return coverage.gaps(from, to).sumOf { it.last - it.first + 1 }
    }

    /** Libera o arquivo do spool (chamado no fim da sessão). */
    fun closeHistory() = this.historico.close()
}
