/*
 * PORTE ASW4 - copia da suite de referencia da linha PC.
 * Origem: core-fix2\Simulator.kt
 * SHA-256: 8C97ACE01EAD257625284D4CD764200DCA01BBEC82E044D2FF6016C2011EB788
 * Diferenca: package do app, import de exitProcess removido e main removido (o driver e JUnit).
 */
package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW1 (isolado, JVM puro) -- simulador acoplado com relogio virtual.
 *
 * Reproduz o simulate() ASW0B (90/300 s x FAST/SLOW x SEGMENT/NONE)
 * com o decoder injetado e o relogio virtual acoplado a janela e ao
 * custo Tdec. Dois modos de auditoria, isolados por opcao:
 *  - legacyAccounting: fator 32 B/amostra do runner ASW0B (reproducao);
 *  - publishAtDecodeEnd=false: publicacao no tick de inicio do decode
 *    (comportamento do simulador ASW0B); true (corrigido) publica so
 *    no fim do decode, com fila de aplicacao pendente.
 * O prototipo usa os modos corrigidos; o legado existe apenas para
 * isolar diferenca de contabilidade de diferenca de comportamento.
 */
data class TruthWord(val surface: String, val startSample: Long, val endSample: Long)

fun genStream(durS: Double, continuous: Boolean = false): List<TruthWord> {
    val words = mutableListOf<TruthWord>()
    var t = 200L * 16L
    var i = 0
    val durSamples = (durS * 16000).toLong()
    while (t < durSamples) {
        val end = t + 450L * 16L
        words.add(TruthWord("p$i", t, end))
        i++
        t = if (!continuous && i % 18 == 0) end + 800L * 16L else end
    }
    return words.filter { it.endSample <= durSamples }
}

fun decoderOut(truth: List<TruthWord>, ws: Long, we: Long, level: String): Pair<List<String>, List<SegmentTime>> {
    val sel = truth.filter { it.endSample > ws && it.startSample < we }
    val words = sel.map { it.surface }
    if (level == "NONE" || sel.isEmpty()) return words to emptyList()
    val winMs = (we - ws) / 16.0
    if (level == "WORD") {
        val segs = sel.map {
            SegmentTime(it.surface, maxOf(0.0, (it.startSample - ws) / 16.0), minOf(winMs, (it.endSample - ws) / 16.0))
        }
        return words to segs
    }
    // SEGMENT: frases separadas por pausas (gap > 450 ms)
    val groups = mutableListOf<MutableList<TruthWord>>()
    var cur = mutableListOf(sel[0])
    for (w in sel.drop(1)) {
        if (w.startSample - cur.last().endSample > 450L * 16L) {
            groups.add(cur); cur = mutableListOf(w)
        } else cur.add(w)
    }
    groups.add(cur)
    val segs = groups.map { g ->
        SegmentTime(
            g.joinToString(" ") { it.surface },
            maxOf(0.0, (g.first().startSample - ws) / 16.0),
            minOf(winMs, (g.last().endSample - ws) / 16.0),
        )
    }
    return words to segs
}

data class SimOptions(
    val legacyAccounting: Boolean = false,
    val publishAtDecodeEnd: Boolean = true,
    val continuous: Boolean = false,
    val burstWindowS: Pair<Double, Double>? = null,
    val burstMultiplier: Double = 3.0,
)

data class PassTrace(
    val decodeStartS: Double, val decodeEndS: Double, val publishS: Double,
    val wsMs: Long, val weMs: Long, val reason: String, val kCommit: Int,
    val trimMs: Long?, val stall: Int, val pendingDivSize: Int,
    val level: String, val windowS: Double,
    val committedCount: Int = 0, val provisionalCount: Int = 0,
)

data class SimResult(
    val durS: Double, val profile: String, val times: String,
    val legacyAccounting: Boolean, val publishAtDecodeEnd: Boolean, val continuous: Boolean,
    val passes: Int, val maxJanelaS: Double, val lagPicoS: Double, val lagFinalS: Double,
    val filaPico: Int, val catchupEventos: Int,
    val confirmadoAteS: Double, val committedPalavras: Int, val forcadoPalavras: Int,
    val peakRingBytes: Long, val peakRingKiBCap960: Double,
    val peakSpoolBytes: Long, val peakSpoolMiB: Double, val spoolBytesFinalModelo: Long,
    val spoolBytesFinalRecalculado: Long,
    val lostAmostras: Long, val lacunasCobertura: Int, val repeatedSamples: Long,
    val terminal: String, val naoResolvidasDescartadas: Int,
    val palavrasVerdadeNaoComitadas: Int, val descartadasComEvidencia: Int,
    val eventosForcado: Int, val verdadePalavras: Int,
    val pararS: Double, val ultimoPublishS: Double, val terminalS: Double,
    val tempoDrenoDecodesS: Double, val inflightResidualS: Double, val tempoResiduoCompletoS: Double,
    val wsAvancosSemTrim: Int, val publishesAntesDoFimDecode: Int,
    val maxPendingAgeS: Double, val firstVisibleS: Double?, val firstConfirmedS: Double?,
    val maxSemAvancoConfirmadoS: Double, val revisoesProvisorias: Int,
    val firstCeilingS: Double?, val committedText: String, val forcedText: String,
    val trace: List<PassTrace>,
    val unresolvedExit: Int = 0, val schedSeparatedWords: Int = 0,
    val schedDeferredAdvances: Int = 0, val criticalSuspects: Int = 0,
    val dupCommitDropped: Int = 0, val closureEdgeResolved: Int = 0,
    val schedDupSkipped: Int = 0, val schedSepIneligible: Int = 0,
    val bridgeVariantHeadDropped: Int = 0, val bridgeFallbackSpanRejected: Int = 0,
    val realignSpanRejected: Int = 0, val positionalSpanRejected: Int = 0,
    val bandedTieSpanResolved: Int = 0, val holdCeilingSeparatedWords: Int = 0,
    val ceilingDeferred: Int = 0, val tokenBoundaryWords: Int = 0,
)

fun round2(x: Double): Double =
    java.math.BigDecimal(x).setScale(2, java.math.RoundingMode.HALF_EVEN).toDouble()

fun interface InjectedDecoder {
    fun decode(ws: Long, we: Long, level: String): Pair<List<String>, List<SegmentTime>>
}

private class PendingApply(
    val effectiveS: Double,
    val decodeStartS: Double,
    val decodeEndS: Double,
    val inp: PassInput,
    val afterApply: (PassResult) -> Unit,
)

fun simulate(
    durS: Double,
    profile: String,
    level: String,
    options: SimOptions = SimOptions(),
    decoder: InjectedDecoder? = null,
): SimResult {
    val truth = genStream(durS, options.continuous)
    val dec: InjectedDecoder = decoder ?: InjectedDecoder { ws, we, lvl -> decoderOut(truth, ws, we, lvl) }
    val totalEnd = truth.lastOrNull()?.endSample ?: 0L
    val st = StreamState()
    st.spoolCapBytes = Pcm.SPOOL_CAP_BYTES
    fun tdec(windowS: Double, tS: Double): Double {
        var base = if (profile == "FAST") 0.35 + 0.05 * windowS else 0.9 + 0.30 * windowS
        val bw = options.burstWindowS
        if (bw != null && tS >= bw.first && tS < bw.second) base *= options.burstMultiplier
        return base
    }
    val factor: Long = if (options.legacyAccounting) 32L else 2L
    var t = 0.0
    var workerFree = 0.0
    var tdecHat = tdec(4.0, 0.0)
    var analysedEnd = 0L
    var schedWs = 0L
    var maxWindow = 0.0
    var peakLag = 0.0
    var peakQueue = 0
    var peakRingBytes = 0L
    var peakRingKiB = 0.0
    var peakSpoolBytes = 0L
    var catchup = false
    var catchupEvents = 0
    var passes = 0
    var wsAvancosSemTrim = 0
    var publishesAntes = 0
    var firstCeilingS: Double? = null
    var lastPublishS = 0.0
    val traces = mutableListOf<PassTrace>()
    val pendings = mutableListOf<PendingApply>()
    val ledger = CoverageLedger()
    var maxPendingAgeS = 0.0

    fun notePendingAge(inp: PassInput) {
        val prov = st.pendingDiv + st.prevTail
        if (prov.isNotEmpty()) {
            val ageS = (inp.weSample - prov.first().approxStartSample) / 16000.0
            if (ageS > maxPendingAgeS) maxPendingAgeS = ageS
        }
    }

    fun firePendings(upToS: Double) {
        val due = pendings.filter { it.effectiveS <= upToS + 1e-9 }
        if (due.isEmpty()) return
        pendings.removeAll(due)
        for (pd in due.sortedBy { it.effectiveS }) {
            val r = onPass(st, pd.inp)
            passes++
            notePendingAge(pd.inp)
            pd.afterApply(r)
            val windowS = (pd.inp.weSample - pd.inp.wsSample) / 16000.0
            traces.add(
                PassTrace(
                    pd.decodeStartS, pd.decodeEndS, pd.effectiveS,
                    pd.inp.wsSample / 16, pd.inp.weSample / 16,
                    pd.inp.reason.name, r.kCommit, r.trim?.div(16),
                    r.stall, r.pendingDiv.size, r.level, windowS,
                    st.committed.size, st.pendingDiv.size + st.prevTail.size,
                )
            )
            if (r.trim == null && windowS >= 16.0 && firstCeilingS == null) firstCeilingS = pd.effectiveS
            if (pd.effectiveS < pd.decodeEndS - 1e-9) publishesAntes++
            if (pd.effectiveS > lastPublishS) lastPublishS = pd.effectiveS
        }
    }

    while (t < durS) {
        t += 0.25
        firePendings(t)
        val captured = minOf(totalEnd, (t * 16000).toLong())
        val lagS = (captured - analysedEnd) / 16000.0
        if (lagS > peakLag) peakLag = lagS
        // ring: bytes retidos entre ws do agendador e o capturado (limitado a 30 s)
        val ringNowKayB = if (options.legacyAccounting) {
            minOf(maxOf(0L, captured - schedWs) * 32L / 1024.0, 960.0)
        } else {
            minOf(maxOf(0L, captured - schedWs) * 2L, Pcm.RING_BYTES) / 1024.0
        }
        if (ringNowKayB > peakRingKiB) peakRingKiB = ringNowKayB
        val ringBytesNow = if (options.legacyAccounting) (ringNowKayB * 1024).toLong()
            else minOf(maxOf(0L, captured - schedWs) * 2L, Pcm.RING_BYTES)
        if (ringBytesNow > peakRingBytes) peakRingBytes = ringBytesNow
        val spoolExcessSamples = maxOf(0L, captured - (schedWs + 30000L * 16L))
        val spoolNow = spoolExcessSamples * factor
        if (spoolNow > peakSpoolBytes) peakSpoolBytes = spoolNow
        if (t < workerFree) peakQueue = maxOf(peakQueue, 1)
        if (lagS > 20 && !catchup) { catchup = true; catchupEvents++ }
        if (catchup && lagS < 6) catchup = false
        val stepS = Governor.stepSeconds(tdecHat)
        if (t >= workerFree && captured - analysedEnd >= stepS * 16000 && captured > analysedEnd) {
            var td: Double
            if (catchup) {
                // ASW1U SS2.3: bloco cresce 2s por adiamento do episodio (teto 32s)
                val catchWinMs = minOf(32000L, 12000L + st.ceilingDeferEpisode * 2000L)
                val blkEnd = minOf(schedWs + catchWinMs * 16L, captured)
                val (words, segs) = dec.decode(schedWs, blkEnd, level)
                st.spoolBytes = maxOf(0L, captured - (schedWs + 30000L * 16L)) * factor
                val inp = PassInput(
                    wsSample = schedWs, weSample = blkEnd, words = words, segments = segs,
                    reason = Reason.STREAMING, declaredLevel = level, decodeEndSample = blkEnd,
                )
                td = tdec(catchWinMs / 1000.0, t)
                maxWindow = maxOf(maxWindow, (blkEnd - schedWs) / 16000.0)
                val wsBefore = schedWs
                val after: (PassResult) -> Unit = { r ->
                    analysedEnd = maxOf(analysedEnd, blkEnd)
                    ledger.addAnalysed(inp.wsSample, blkEnd)
                    var desired = if (blkEnd < captured) blkEnd - 2000L * 16L else st.ws
                    if (r.trim != null) desired = maxOf(desired, r.trim)
                    // ASW1U SS2.3: teto adiado no Contrato mantem a janela (sem avancar)
                    // ASW1S SS2.5: nunca avancar sobre provisorio nao confirmado
                    // sem contar -- adia o avanco (se progride) ou separa em forced[].
                    // Em NONE os spans sao proporcionais a janela (ficcao): a
                    // separacao nao se aplica (comportamento ASW1R + contagem).
                    var nw = desired
                    val firstUnc = if (level == "NONE") null else earliestUnconfirmedStart(st)
                    if (r.deferred) {
                        nw = wsBefore
                    } else if (firstUnc != null && desired > firstUnc) {
                        if (firstUnc > wsBefore) { nw = firstUnc; st.schedDeferredAdvances += 1 }
                        else {
                            // ASW1T SS2.2: separa so o elegivel; o que restar adia
                            // o avanco (se progride) ou avanca contando na saida.
                            // ASW1U SS2.3 (D3): separacao inelegivel com provisorio
                            // presente na hipotese adia (mantem schedWs) ate o limite.
                            val sepMoved = separateUnconfirmedBefore(st, desired)
                            val nowFirst = earliestUnconfirmedStart(st)
                            val provNow = st.pendingDiv + st.prevTail
                            val presentNow = provNow.isNotEmpty() && provNow.any { cw ->
                                inp.words.any { Contract.wordsAgree(cw.norm, Contract.norm(it)) }
                            }
                            nw = when {
                                sepMoved == 0 && nowFirst != null && nowFirst <= desired && presentNow &&
                                    st.ceilingDeferEpisode < Contract.CEILING_DEFER_MAX -> {
                                    st.ceilingDeferred += 1; st.ceilingDeferEpisode += 1; wsBefore
                                }
                                nowFirst == null || nowFirst > desired -> desired
                                nowFirst > wsBefore -> { st.schedDeferredAdvances += 1; nowFirst }
                                else -> desired
                            }
                        }
                    }
                    if (blkEnd < captured && r.trim == null && nw > wsBefore) wsAvancosSemTrim++
                    schedWs = nw
                }
                if (options.publishAtDecodeEnd) {
                    pendings.add(PendingApply(t + td, t, t + td, inp, after))
                } else {
                    val r = onPass(st, inp); passes++; notePendingAge(inp); after(r)
                    traces.add(PassTrace(t, t + td, t, inp.wsSample / 16, inp.weSample / 16, "STREAMING", r.kCommit, r.trim?.div(16), r.stall, r.pendingDiv.size, r.level, (blkEnd - inp.wsSample) / 16000.0, st.committed.size, st.pendingDiv.size + st.prevTail.size))
                    if (td > 0) publishesAntes++
                    lastPublishS = maxOf(lastPublishS, t)
                }
            } else {
                // ASW1U SS2.3: janela pode crescer ate 32s durante adiamento de teto
                val capMs = if (st.ceilingDeferEpisode > 0) 32000L else 16000L
                val we = if (captured - schedWs > capMs * 16L) minOf(captured, schedWs + capMs * 16L) else captured
                if (we <= analysedEnd) {
                    continue // bloqueado no teto: nao redecodifica a mesma janela; atraso/spool contam ate catch-up
                }
                val (words, segs) = dec.decode(schedWs, we, level)
                val inp = PassInput(
                    wsSample = schedWs, weSample = we, words = words, segments = segs,
                    reason = Reason.STREAMING, declaredLevel = level, decodeEndSample = we,
                )
                td = tdec((we - inp.wsSample) / 16000.0, t)
                maxWindow = maxOf(maxWindow, (we - inp.wsSample) / 16000.0)
                if (we - inp.wsSample >= 16L * 16000L && firstCeilingS == null) firstCeilingS = t
                val after: (PassResult) -> Unit = { r ->
                    analysedEnd = maxOf(analysedEnd, we)
                    ledger.addAnalysed(inp.wsSample, we)
                    schedWs = r.trim ?: st.ws
                }
                if (options.publishAtDecodeEnd) {
                    pendings.add(PendingApply(t + td, t, t + td, inp, after))
                } else {
                    val r = onPass(st, inp); passes++; notePendingAge(inp); after(r)
                    traces.add(PassTrace(t, t + td, t, inp.wsSample / 16, inp.weSample / 16, "STREAMING", r.kCommit, r.trim?.div(16), r.stall, r.pendingDiv.size, r.level, (we - inp.wsSample) / 16000.0, st.committed.size, st.pendingDiv.size + st.prevTail.size))
                    publishesAntes++
                    lastPublishS = maxOf(lastPublishS, t)
                }
            }
            tdecHat = Governor.updateHat(tdecHat, td)
            workerFree = t + td
        }
    }
    val pararS = t
    // inferencia em voo ao Parar
    val inflightResidual = if (pendings.isNotEmpty()) maxOf(0.0, pendings.maxOf { it.effectiveS } - pararS) else 0.0
    firePendings(Double.MAX_VALUE)
    // Dreno no Parar: blocos sequenciais de 12 s ate o fim exclusivo + FINAL
    var drainDecodesS = 0.0
    var guard = 0
    var drainWs = schedWs
    var drainWillPublishS = pararS + inflightResidual
    var finalDoneSim = false
    while (!finalDoneSim && guard < 1000) {
        if (drainWs >= totalEnd) break
        guard++
        val blkEnd = minOf(drainWs + 12000L * 16L, totalEnd)
        val last = blkEnd >= totalEnd
        val (words, segs) = dec.decode(drainWs, blkEnd, level)
        val inp = PassInput(
            wsSample = drainWs, weSample = blkEnd, words = words, segments = segs,
            reason = if (last) Reason.FINAL_STOP else Reason.STREAMING,
            declaredLevel = level, decodeEndSample = blkEnd, decodeHadPad = last,
        )
        val td = tdec((blkEnd - drainWs) / 16000.0, pararS + drainDecodesS)
        drainDecodesS += td
        val r = onPass(st, inp)
        notePendingAge(inp)
        traces.add(
            PassTrace(
                pararS + drainDecodesS - td, pararS + drainDecodesS, pararS + drainDecodesS,
                drainWs / 16, blkEnd / 16, inp.reason.name, r.kCommit, r.trim?.div(16),
                r.stall, r.pendingDiv.size, r.level, (blkEnd - drainWs) / 16000.0, st.committed.size, st.pendingDiv.size + st.prevTail.size,
            )
        )
        drainWillPublishS = pararS + inflightResidual + drainDecodesS
        ledger.addAnalysed(drainWs, blkEnd)
        analysedEnd = maxOf(analysedEnd, blkEnd)
        if (last) { finalDoneSim = true; break }
        var nd = maxOf(blkEnd - 2000L * 16L, r.trim ?: 0L)
        // ASW1T SS2.2: no dreno, adiar ao inicio do provisorio (progresso) em vez
        // de despejar em forced[] so para avancar; a janela final entao cobre o
        // provisorio e o fechamento resolve por span.
        val firstUncD = if (level == "NONE") null else earliestUnconfirmedStart(st)
        drainWs = when {
            r.trim != null -> nd
            firstUncD != null && firstUncD > drainWs && firstUncD < nd -> { st.schedDeferredAdvances += 1; firstUncD }
            else -> { if (level != "NONE") separateUnconfirmedBefore(st, nd); nd }
        }
    }
    if (traces.isNotEmpty()) lastPublishS = maxOf(lastPublishS, drainWillPublishS)
    val terminal = finalize(st, pendingSpool = 0)
    val tempoResiduo = inflightResidual + drainDecodesS
    // cobertura final pela ledger (intervalos [inicio,fim) analisados)
    val gaps = ledger.gaps(0, totalEnd)
    val spoolFinalRecalc = if (options.legacyAccounting) {
        maxOf(0L, totalEnd - (schedWs + 30000L * 16L)) * 32L
    } else {
        maxOf(0L, totalEnd - (schedWs + 30000L * 16L)) * 2L
    }
    val confirmedEndS: Double = if (st.committed.isNotEmpty()) {
        val idx = st.committed.last().surface.removePrefix("p").toIntOrNull()
        if (idx != null && idx in truth.indices) truth[idx].endSample / 16000.0 else 0.0
    } else 0.0
    val truthSurfaces = truth.map { it.surface }.toSet()
    val committedSurfaces = st.committed.map { it.surface }.toSet()
    // progresso visivel/confirmado e revisoes derivados da trilha
    val firstVisible = traces.firstOrNull { it.committedCount + it.provisionalCount > 0 }?.publishS
    val firstConfirmed = traces.firstOrNull { it.kCommit > 0 }?.publishS
    var maxSemAvanco = 0.0
    var prevConfirmS = 0.0
    var seenConfirm = false
    for (tr in traces) {
        if (tr.kCommit > 0) {
            val gap = tr.publishS - prevConfirmS
            if (!seenConfirm || gap > maxSemAvanco) maxSemAvanco = gap
            prevConfirmS = tr.publishS
            seenConfirm = true
        }
    }
    if (!seenConfirm) maxSemAvanco = pararS
    var revisoes = 0
    for (i in 1 until traces.size) {
        if (traces[i].provisionalCount != traces[i - 1].provisionalCount &&
            traces[i].committedCount + traces[i].provisionalCount > 0
        ) revisoes++
    }
    return SimResult(
        durS = durS, profile = profile, times = level,
        legacyAccounting = options.legacyAccounting,
        publishAtDecodeEnd = options.publishAtDecodeEnd, continuous = options.continuous,
        passes = passes,
        maxJanelaS = round2(maxWindow),
        lagPicoS = round2(peakLag),
        lagFinalS = round2(maxOf(0.0, (totalEnd - analysedEnd) / 16000.0)),
        filaPico = peakQueue, catchupEventos = catchupEvents,
        confirmadoAteS = round2(confirmedEndS),
        committedPalavras = st.committed.size, forcadoPalavras = st.forced.size,
        peakRingBytes = peakRingBytes, peakRingKiBCap960 = peakRingKiB,
        peakSpoolBytes = peakSpoolBytes,
        peakSpoolMiB = peakSpoolBytes / 1048576.0,
        spoolBytesFinalModelo = st.spoolBytes,
        spoolBytesFinalRecalculado = spoolFinalRecalc,
        lostAmostras = st.lostSamples,
        lacunasCobertura = gaps.size,
        repeatedSamples = ledger.repeatedSamples(),
        terminal = terminal,
        naoResolvidasDescartadas = st.unresolvedDropped,
        palavrasVerdadeNaoComitadas = (truthSurfaces - committedSurfaces).size,
        descartadasComEvidencia = st.discardedWithEvidence,
        eventosForcado = st.forcedEvents,
        verdadePalavras = truth.size,
        pararS = pararS, ultimoPublishS = lastPublishS, terminalS = pararS + tempoResiduo,
        tempoDrenoDecodesS = drainDecodesS, inflightResidualS = inflightResidual,
        tempoResiduoCompletoS = tempoResiduo,
        wsAvancosSemTrim = wsAvancosSemTrim,
        publishesAntesDoFimDecode = publishesAntes,
        maxPendingAgeS = maxPendingAgeS, firstVisibleS = firstVisible, firstConfirmedS = firstConfirmed,
        maxSemAvancoConfirmadoS = maxSemAvanco, revisoesProvisorias = revisoes,
        firstCeilingS = firstCeilingS,
        committedText = st.committedText(), forcedText = st.forcedText(),
        trace = traces,
        unresolvedExit = st.unresolvedExit, schedSeparatedWords = st.schedSeparatedWords,
        schedDeferredAdvances = st.schedDeferredAdvances, criticalSuspects = st.criticalSuspects.size,
        dupCommitDropped = st.dupCommitDropped, closureEdgeResolved = st.closureEdgeResolved,
        schedDupSkipped = st.schedDupSkipped, schedSepIneligible = st.schedSepIneligible,
        bridgeVariantHeadDropped = st.bridgeVariantHeadDropped, bridgeFallbackSpanRejected = st.bridgeFallbackSpanRejected,
        realignSpanRejected = st.realignSpanRejected, positionalSpanRejected = st.positionalSpanRejected,
        bandedTieSpanResolved = st.bandedTieSpanResolved, holdCeilingSeparatedWords = st.holdCeilingSeparatedWords,
        ceilingDeferred = st.ceilingDeferred, tokenBoundaryWords = st.tokenBoundaryWords,
    )
}
