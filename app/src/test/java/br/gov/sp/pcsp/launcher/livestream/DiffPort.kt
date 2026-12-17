package br.gov.sp.pcsp.launcher.livestream

import org.json.JSONObject

/**
 * ASW4 — lado PORTE do diferencial: roda o harness portado sobre
 * `LiveStreamContract.kt` (o núcleo portado) com as decodificações gravadas.
 */
fun runPortReplay(
    cell: DiffCell,
    pcm: ShortArray,
    lookupMs: (Long, Long, String) -> JSONObject?,
): DiffOutcome {
    val missing = mutableListOf<String>()
    fun toDecode(w: JSONObject?): DecodeOut {
        if (w == null) return DecodeOut(emptyList(), emptyList(), emptyList())
        val words = w.getJSONArray("words")
        fun segs(name: String): List<SegmentTime> {
            val a = w.optJSONArray(name) ?: return emptyList()
            return List(a.length()) { i ->
                val s = a.getJSONObject(i)
                SegmentTime(s.getString("text"), s.getDouble("t0"), s.getDouble("t1"))
            }
        }
        return DecodeOut(
            words = List(words.length()) { words.getString(it) },
            segments = segs("segments"),
            wordTimes = segs("wordTimes"),
        )
    }

    val dec = object : FinalPadDecoder {
        override val telem = mutableListOf<Asw2Telem>()
        private fun d(ws: Long, we: Long, level: String): DecodeOut {
            val w = lookupMs(ws / 16, we / 16, level)
            if (w == null) missing.add("${ws / 16}|${we / 16}|$level")
            return toDecode(w)
        }

        override fun decode(ws: Long, we: Long, declaredLevel: String): DecodeOut = d(ws, we, declaredLevel)

        override fun decodePrompt(ws: Long, we: Long, declaredLevel: String, prompt: String?): DecodeOut =
            d(ws, we, declaredLevel)

        override fun decodeFinalPadded(
            ws: Long, weLogical: Long, declaredLevel: String, prompt: String?,
            padSamples: Long, padDecode: (Long, Long, String, String?) -> DecodeOut,
        ): DecodeOut = d(ws, weLogical + padSamples, declaredLevel)

        override fun close() {}
    }

    val res = asw3eReplay(
        pcmSamples = pcm.size.toLong(),
        profile = cell.profile,
        declaredLevel = cell.level,
        decoder = dec,
        pcm = pcm,
        phaseMs = cell.phaseMs,
        stepOverrideS = cell.stepOverrideS,
        arm = cell.arm,
        stopAtS = cell.stopAtS,
        clockMode = cell.clockMode,
        thermalT1S = cell.thermalT1S,
        thermalT2S = cell.thermalT2S,
        finalPadSamples = cell.padSamples,
        finalPadDecode = if (cell.padSamples > 0L) { ws, we, lvl, _ ->
            dec.decodeFinalPadded(ws, we, lvl, null, cell.padSamples) { _, _, _, _ ->
                DecodeOut(emptyList(), emptyList(), emptyList())
            }
        } else null,
    )
    val st = res.st
    val terminal = finalize(st, pendingSpool = 0)
    val exp = exportRecord(st, terminal)
    val bound = if (cell.stopAtS != null) minOf(pcm.size.toLong(), (cell.stopAtS * 16000).toLong()) else pcm.size.toLong()
    val gaps = res.ledger.gaps(0, bound).size

    val fin = linkedMapOf<String, Any?>(
        "terminal" to terminal,
        "terminalCount" to st.terminalCount,
        "committedText" to exp.committedText,
        "forcedText" to exp.unconfirmedForcedText,
        "provisionalAtExport" to exp.provisionalText,
        "committedWords" to st.committed.size,
        "forcedWords" to st.forced.size,
        "unresolvedDropped" to st.unresolvedDropped,
        "lostSamples" to st.lostSamples,
        "loopGuardHeld" to st.loopGuardHeld,
        "presenceHeldWords" to st.presenceHeldWords,
        "holdCeilingSeparatedWords" to st.holdCeilingSeparatedWords,
        "ceilingDumpedWords" to st.ceilingDumpedWords,
        "finalPrefixReemitDropped" to st.finalPrefixReemitDropped,
        "schedSeparatedWords" to st.schedSeparatedWords,
        "forcedEvents" to st.forcedEvents,
        "discardedOverSilence" to st.discardedOverSilence,
        "integral" to exp.integral,
        "everForced" to st.everForced,
        "closureWithoutTimes" to st.closureWithoutTimes,
        "ambiguousBridge" to st.ambiguousBridge,
        "ceilingBlockedFinal" to st.ceilingBlocked,
        "loopSuspect" to st.loopSuspect,
        "nonSpeechFiltered" to st.nonSpeechFiltered,
        "revisedBySubstitution" to st.revisedBySubstitution,
        "segEdgeOvershoot" to st.segEdgeOvershoot,
        "unresolvedExit" to st.unresolvedExit,
        "unresolvedClosurePending" to st.unresolvedClosurePending,
        "unresolvedClosureTail" to st.unresolvedClosureTail,
        "unresolvedFinalizeCount" to st.unresolvedFinalizeCount,
        "dupSpanDropped" to st.dupSpanDropped,
        "discardedOverSilenceClosure" to st.discardedOverSilenceClosure,
        "discardedOverSilenceExit" to st.discardedOverSilenceExit,
        "discardedOverSilenceEmpty" to st.discardedOverSilenceEmpty,
        "loopGuardRewritten" to st.loopGuardRewritten,
        "loopHeldFromRepeat" to st.loopHeldFromRepeat,
        "unresolvedLoopHeld" to st.unresolvedLoopHeld,
        "presenceDeferred" to st.presenceDeferred,
        "dupCommitDropped" to st.dupCommitDropped,
        "schedDupSkipped" to st.schedDupSkipped,
        "schedSepIneligible" to st.schedSepIneligible,
        "healedCount" to st.healedCount,
        "discardedWithEvidence" to st.discardedWithEvidence,
        "criticalWatchesAtEnd" to st.criticalWatches.size,
        "stallFinal" to st.stall,
        "coverageGaps" to gaps,
        "repeatedSamples" to res.ledger.repeatedSamples(),
    )
    val trs = res.traces.map { tr ->
        linkedMapOf<String, Any?>(
            "seq" to tr.seq, "wsMs" to tr.wsMs, "weMs" to tr.weMs, "reason" to tr.reason,
            "kCommit" to tr.kCommit, "trimMs" to tr.trimMs, "stall" to tr.stall, "level" to tr.level,
            "windowS" to tr.windowS, "committedCount" to tr.committedCount,
            "provisionalCount" to tr.provisionalCount, "deltaText" to tr.deltaText,
            "ratio" to tr.ratio, "cutAmb" to tr.cutAmb, "poolSize" to tr.poolSize, "bridgeCut" to tr.bridgeCut,
        )
    }
    return DiffOutcome(fin, trs, missing)
}
