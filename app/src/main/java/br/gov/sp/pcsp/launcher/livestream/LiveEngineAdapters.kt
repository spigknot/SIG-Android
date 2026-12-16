/*
 * PORTE ASW4 - copia VERBATIM (adaptadores (perfil efetivo, teto de tokens, guarda de loop, nível de sinal)).
 * Origem normativa: docs/especialista/whisper/testes/evidencias/asw3g-guarda-loop-porte-20261216/fontes/core-fix2/Adapters.kt
 * SHA-256 da origem: CE1D77B874B6797A6666F722BC12447388B6E9EE319E6EB6E35A1A37931B3D13
 * Unica diferenca em relacao a origem: este cabecalho e a linha package (app/livestream).
 * Nenhum limiar, regra ou ordem de decisao foi alterado no porte.
 */
package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW1 (isolado, JVM puro) -- adaptadores de hipotese/capacidades.
 *
 * Diretriz permanente: preservar Tiny/Base/Small/Large V3 Turbo,
 * whisper.cpp e ONNX Runtime nas combinacoes suportadas, sem troca
 * silenciosa. Modelo solicitado x efetivo ficam registrados; nivel de
 * tempos efetivo (WORD/SEGMENT/NONE) vem da validacao do seam, nunca
 * da declaracao. WORD so eh habilitado com prova por motor (aqui:
 * capacidade sintetica injetada pelo decoder de teste).
 */
data class EngineProfile(
    val engine: String,          // whisper.cpp | onnxruntime
    val model: String,           // tiny | base | small | large-v3-turbo
    val declaredTimesLevel: String,
    val wordTimesProven: Boolean = false,
    val maxTokensPerWindow: Int = Int.MAX_VALUE,
)

data class Resolution(
    val requested: EngineProfile,
    val effective: EngineProfile?,
    val explicitAlternative: EngineProfile?,
    val note: String,
)

/** Nunca substitui em silencio: sem o pedido disponivel, effective=null e a alternativa eh explicita. */
fun resolveProfile(requested: EngineProfile, available: List<EngineProfile>, userAcceptedAlternative: Boolean): Resolution {
    val exact = available.firstOrNull { it.engine == requested.engine && it.model == requested.model }
    if (exact != null) {
        return Resolution(requested, exact, null, "pedido disponivel; efetivo = solicitado")
    }
    val alt = available.firstOrNull { it.model == requested.model }
        ?: available.firstOrNull()
    return if (userAcceptedAlternative && alt != null) {
        Resolution(requested, alt, alt, "alternativa explicita aceita pelo usuario; efetivo != solicitado")
    } else {
        Resolution(requested, null, alt, "pedido indisponivel; nenhuma troca silenciosa")
    }
}

/** Nivel efetivo no seam: WORD declarado sem prova vira SEGMENT/NONE conforme validacao. */
fun effectiveProfileLevel(p: EngineProfile, segments: List<SegmentTime>, ws: Long, we: Long): String {
    val declared = if (p.declaredTimesLevel == "WORD" && !p.wordTimesProven) "SEGMENT" else p.declaredTimesLevel
    return Contract.effectiveLevel(declared, segments, ws, we)
}

data class TokenCeilingResult(val acceptedWords: List<Word>, val ceilingHit: Boolean, val guardTriggered: Boolean)

/**
 * Guarda de loop/tokens por capacidade: corta a hipotese no teto de
 * tokens do perfil e sinaliza. Nao confirma nada (so limita a entrada).
 * Capacidades aqui sao sinteticas de teste (o teto 195 da HTP vem do
 * parecer Fase 1.3); nenhuma qualificacao real de motor/modelo.
 */
fun applyTokenCeiling(words: List<Word>, maxTokens: Int): TokenCeilingResult {
    val hit = words.size > maxTokens
    val accepted = if (hit) words.take(maxTokens) else words
    val loop = Contract.loopRegion(accepted) != null
    return TokenCeilingResult(accepted, hit, loop)
}

/** Guarda DEF-ORT-004 (loop "o que e o que e..."): repeticao imediata/2-grama; <=4 repeticoes p/ sinalizar. */
object LoopGuard {
    fun suspect(words: List<Word>): Int? = Contract.loopRegion(words)
    fun repetitionsUntilSuspect(words: List<Word>): Int {
        // conta repeticoes 2-grama ate o limiar (3) ser atingido; 0 se nunca
        val norms = words.map { it.norm }
        val seen = mutableMapOf<Pair<String, String>, Int>()
        for (i in 0 until norms.size - 1) {
            val g = norms[i] to norms[i + 1]
            seen[g] = (seen[g] ?: 0) + 1
            if ((seen[g] ?: 0) >= 3) return seen[g] ?: 0
        }
        return 0
    }
}

/**
 * Gate de nivel de sinal simulado (valores sinteticos -50/-46 dBFS do
 * parecer Fase 1.3). Banda intermediario eh INDETERMINADO: sinais
 * indistinguiveis nao sao decididos pelo oraculo nem por calibracao
 * acustica (nenhuma alegacao acustica nesta etapa).
 */
enum class SignalClass { SILENCE, LOW_SPEECH, INDETERMINATE }

object LevelGate {
    fun classify(rmsDbfs: Double): SignalClass = when {
        rmsDbfs <= -49.0 -> SignalClass.SILENCE
        rmsDbfs >= -46.0 -> SignalClass.LOW_SPEECH
        else -> SignalClass.INDETERMINATE
    }
}
