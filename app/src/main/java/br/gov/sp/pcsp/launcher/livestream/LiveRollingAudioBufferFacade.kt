package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW5E §2.2 — leitura de uma janela PCM com o que foi pedido, o que foi
 * entregue e a origem. O anel é a única origem de bytes (o spool é
 * contabilidade de excedente e não guarda cópia); [audioCompleto] é falso
 * quando o início pedido já saiu do anel ou o fim ainda não foi capturado.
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
 * ASW5E §2.2 — porta do PCM para o decodificador. Janela não inteiramente
 * retida, vazia ou com alinhamento ímpar é **recusada antes do motor**: antes,
 * o ORT recebia o trecho curto e lançava "PCM16 mono incompleto" (ou pior,
 * decodificava PCM parcial silenciosamente). A mensagem carrega pedido,
 * entregue, origem, alinhamento e amostras faltantes.
 */
object LivePcmWindowGate {
    fun usable(read: LivePcmWindowRead): Boolean =
        read.audioCompleto && read.bytes.isNotEmpty() && read.alignment == "par"

    fun failureMessage(read: LivePcmWindowRead): String =
        "janela PCM indisponivel: pedido=${read.requestedBytes}B entregue=${read.deliveredBytes}B " +
            "origem=${read.origin} alinhamento=${read.alignment} faltando=${read.missingSamples} amostras"
}

/**
 * ASW4 — `LiveRollingAudioBuffer`: o buffer rolante de PCM do contrato, como
 * seam puro e testável.
 *
 * Reúne, com os mesmos números da linha PC:
 * - **anel** de 30 s (960.000 B, S16 mono 16 kHz) que nunca conta como retido o
 *   que já saiu pela frente (`RingBuffer.overwrittenBytes`);
 * - **spool** limitado (256 MiB) cuja saturação vira amostra perdida contada,
 *   nunca silêncio (`Spool.lostSamples`);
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
) {
    /** Anel de 30 s (960.000 B por desenho da ASW1ZB). */
    val ring = RingBuffer(ringCapacityBytes)

    /** Spool de excedente com falha injetável e perda contada. */
    val spool = Spool(spoolCapacityBytes)

    /** Cobertura capturada × analisada. */
    val coverage = CoverageLedger()

    /** Escreve PCM16 little-endian completo (bytes incompletos de amostra são descartados). */
    fun writePcm16(bytes: ByteArray): Long = this.ring.write(bytes)

    /** Amostras ainda retidas no anel. */
    fun retainedSamples(): Long = this.ring.occupancySamples()

    /** Leitura por faixa de amostra absoluta; fora do retido devolve vazio. */
    fun readRange(fromSample: Long, toSample: Long): ByteArray =
        this.ring.readRange(fromSample, toSample)

    /**
     * ASW5E §2.2 — leitura com proveniência e completude. Não mascara perda:
     * se o anel já descartou o início (ou o fim ainda não chegou), devolve o
     * que existe e `audioCompleto=false` com pedido/entregue e alinhamento.
     * O silêncio do pad continua sendo acrescentado só depois de contabilizar
     * o áudio real.
     */
    fun readWindow(fromSample: Long, toSample: Long, padSamples: Long = 0L): LivePcmWindowRead {
        val reqSamples = maxOf(0L, toSample - fromSample)
        val audio = this.readRange(fromSample, toSample)
        val deliveredSamples = audio.size.toLong() / Pcm.BYTES_PER_SAMPLE
        val pad = maxOf(0L, padSamples)
        val padBytes = (pad * Pcm.BYTES_PER_SAMPLE).toInt()
        val bytes = if (padBytes == 0) audio else audio.copyOf(audio.size + padBytes)
        val written = this.ring.writePos / Pcm.BYTES_PER_SAMPLE
        val retainedFrom = written - this.ring.occupancySamples()
        val audioCompleto = reqSamples > 0L && deliveredSamples == reqSamples &&
            fromSample >= retainedFrom && toSample <= written
        return LivePcmWindowRead(
            bytes = bytes,
            requestedBytes = (reqSamples + pad) * Pcm.BYTES_PER_SAMPLE,
            deliveredBytes = bytes.size.toLong(),
            // Amostras incluem o pad (o decodificador recebe o total); o
            // silêncio acrescentado não esconde áudio faltante.
            requestedSamples = reqSamples + pad,
            deliveredSamples = deliveredSamples + pad,
            padSamples = pad,
            origin = "anel",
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

    /** Empurra excedente para o spool; amostras perdidas ficam contadas. */
    fun spoolExcess(bytes: Long): Long = this.spool.add(bytes)

    /** Drena o spool depois de confirmado. */
    fun drainSpool(bytes: Long) = this.spool.drain(bytes)

    /** Perda total contabilizada (spool + anel que já rodou não é perda). */
    fun lostSamples(): Long = this.spool.lostSamples
}
