package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW4 — tipos comuns do diferencial (referência × porte).
 *
 * `DiffCell` traz os parâmetros do replay lidos do recibo selado; `DiffOutcome`
 * é o retrato comparável (campos do fim + passadas). As duas execuções
 * (`runPortReplay` e `runRefReplay`) devolvem o MESMO formato, campo a campo.
 */
data class DiffCell(
    val profile: String,
    val level: String,
    val arm: String,
    val phaseMs: Long,
    val stepOverrideS: Double,
    val stopAtS: Double?,
    val clockMode: String,
    val thermalT1S: Double?,
    val thermalT2S: Double?,
    val padSamples: Long,
)

/** Campos comparados do fim da sessão (mesmos nomes do recibo selado). */
val DIFF_FINAL_KEYS = listOf(
    "terminal", "terminalCount", "committedText", "forcedText", "provisionalAtExport",
    "committedWords", "forcedWords", "unresolvedDropped", "lostSamples",
    "loopGuardHeld", "presenceHeldWords", "holdCeilingSeparatedWords",
    "ceilingDumpedWords", "finalPrefixReemitDropped",
    "schedSeparatedWords", "forcedEvents", "discardedOverSilence", "integral",
    "everForced", "closureWithoutTimes", "ambiguousBridge", "ceilingBlockedFinal",
    "loopSuspect", "nonSpeechFiltered", "revisedBySubstitution", "segEdgeOvershoot",
    "unresolvedExit", "unresolvedClosurePending", "unresolvedClosureTail",
    "unresolvedFinalizeCount", "dupSpanDropped", "discardedOverSilenceClosure",
    "discardedOverSilenceExit", "discardedOverSilenceEmpty", "loopGuardRewritten",
    "loopHeldFromRepeat", "unresolvedLoopHeld", "presenceDeferred", "dupCommitDropped",
    "schedDupSkipped", "schedSepIneligible", "healedCount", "discardedWithEvidence",
    "criticalWatchesAtEnd", "stallFinal", "coverageGaps", "repeatedSamples",
)

/** Campos comparados de cada passada (nomes iguais aos do `ReplayTrace`). */
val DIFF_TRACE_KEYS = listOf(
    "seq", "wsMs", "weMs", "reason", "kCommit", "trimMs", "stall", "level", "windowS",
    "committedCount", "provisionalCount", "deltaText", "ratio", "cutAmb", "poolSize", "bridgeCut",
)

/** Retrato comparável de uma execução. */
data class DiffOutcome(
    val final: Map<String, Any?>,
    val traces: List<Map<String, Any?>>,
    val failures: List<String>,
)
