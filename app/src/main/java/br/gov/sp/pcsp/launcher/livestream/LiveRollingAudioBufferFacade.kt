package br.gov.sp.pcsp.launcher.livestream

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
