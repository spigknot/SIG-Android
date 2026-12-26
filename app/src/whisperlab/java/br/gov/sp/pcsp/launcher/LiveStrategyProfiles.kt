package br.gov.sp.pcsp.launcher

/**
 * R02/Frente A — perfis calibrados da estratégia ao vivo (VAD).
 * R03/Frente A — abordagem principal `C2` (prévia revisável adaptativa).
 *
 * Baseline `B0` (comportamento até a R01): teto de 15 s + silêncio de 3 s nas
 * janelas 2+ (1ª janela curta 2 s / 600 ms para entregar o 1º texto cedo).
 *
 * Alternativa simples `C1` (padrão a partir da R02): mesmo desenho, mas com
 * teto de 8 s + silêncio de 1 s nas janelas 2+ (1ª janela idêntica: 2 s /
 * 600 ms). O objetivo é cortar o congelamento de até 15 s em fala contínua
 * sem reintroduzir fragmentação.
 *
 * Abordagem principal `C2` (padrão a partir da R03): teto de 9 s + silêncio
 * de 1 s nas janelas 2+ (1ª janela idêntica: 2 s / 600 ms), com prévia
 * especulativa adaptativa habilitada (`previewEnabled = true`). A célula de
 * sensibilidade `C2_700` é idêntica, exceto `silenceCutMs = 700`.
 *
 * Valores (contexto/pad iguais em todos):
 * - `B0`: `firstSegmentMs = 2_000`, `firstSilenceCutMs = 600`,
 *   `maxSegmentMs = 15_000`, `silenceCutMs = 3_000`, `contextMs = 2_000`,
 *   `padMs = 300`, prévia desligada.
 * - `C1`: `firstSegmentMs = 2_000`, `firstSilenceCutMs = 600`,
 *   `maxSegmentMs = 8_000`, `silenceCutMs = 1_000`, `contextMs = 2_000`,
 *   `padMs = 300`, prévia desligada.
 * - `C2`: `firstSegmentMs = 2_000`, `firstSilenceCutMs = 600`,
 *   `maxSegmentMs = 9_000`, `silenceCutMs = 1_000`, `contextMs = 2_000`,
 *   `padMs = 300`, prévia ligada (padrão da R03).
 * - `C2_700`: idêntico ao `C2`, exceto `silenceCutMs = 700`, prévia ligada
 *   (célula de sensibilidade para a R05).
 *
 * Seam puro: sem Android, sem I/O. A `WhisperActivity` usa [C2] como
 * `DEFAULT_LIVE_STRATEGY` a partir da R03; o laboratório seleciona
 * `B0` vs `C1` vs `C2` vs `C2_700` por nome
 * ([named]/[WhisperLabSeams.liveStrategySpec]) sem recompilar.
 */
object LiveStrategyProfiles {

    /** Nome do perfil baseline (até a R01). */
    const val B0_NAME = "b0"

    /** Nome da alternativa simples calibrada (padrão da R02). */
    const val C1_NAME = "c1"

    /** Nome da abordagem principal com prévia adaptativa (padrão da R03). */
    const val C2_NAME = "c2"

    /** Nome da célula de sensibilidade da R05 (silêncio de 700 ms). */
    const val C2_700_NAME = "c2_700"

    /** Baseline `B0`: 15 s / 3 s nas janelas 2+. */
    val B0: LiveStrategy.VadSegment = LiveStrategy.VadSegment(
        contextMs = 2_000,
        padMs = 300,
        silenceCutMs = 3_000,
        maxSegmentMs = 15_000,
        firstSegmentMs = 2_000,
        firstSilenceCutMs = 600,
    )

    /** Alternativa simples `C1`: 8 s / 1 s nas janelas 2+. */
    val C1: LiveStrategy.VadSegment = LiveStrategy.VadSegment(
        contextMs = 2_000,
        padMs = 300,
        silenceCutMs = 1_000,
        maxSegmentMs = 8_000,
        firstSegmentMs = 2_000,
        firstSilenceCutMs = 600,
    )

    /** Abordagem principal `C2`: 9 s / 1 s nas janelas 2+, com prévia ligada. */
    val C2: LiveStrategy.VadSegment = LiveStrategy.VadSegment(
        contextMs = 2_000,
        padMs = 300,
        silenceCutMs = 1_000,
        maxSegmentMs = 9_000,
        firstSegmentMs = 2_000,
        firstSilenceCutMs = 600,
    )

    /** Célula de sensibilidade `C2_700`: idêntico ao `C2`, exceto 700 ms. */
    val C2_700: LiveStrategy.VadSegment = LiveStrategy.VadSegment(
        contextMs = 2_000,
        padMs = 300,
        silenceCutMs = 700,
        maxSegmentMs = 9_000,
        firstSegmentMs = 2_000,
        firstSilenceCutMs = 600,
    )

    /**
     * Perfil por nome (`b0`/`c1`/`c2`/`c2_700`, case-insensitive, com/sem
     * prefixo comum). `null` = nome desconhecido (o chamador cai no default
     * do produto).
     */
    fun named(name: String?): LiveStrategy.VadSegment? = when (name?.trim()?.lowercase()) {
        B0_NAME, "baseline", "baseline_b0" -> B0
        C1_NAME, "candidata_c1", "alternativa_c1" -> C1
        C2_NAME, "candidata_c2", "alternativa_c2", "candidata", "principal" -> C2
        C2_700_NAME, "c2-700", "c2_700ms", "candidata_c2_700" -> C2_700
        else -> null
    }

    /** Nome do perfil que [strategy] reproduz (`b0`/`c1`/`c2`/`c2_700`), ou `null`. */
    fun profileName(strategy: LiveStrategy?): String? = when (strategy) {
        is LiveStrategy.VadSegment -> when {
            strategy == B0 -> B0_NAME
            strategy == C1 -> C1_NAME
            strategy == C2 -> C2_NAME
            strategy == C2_700 -> C2_700_NAME
            else -> null
        }
        else -> null
    }

    /**
     * R03/Frente A — o perfil selecionado habilita prévia especulativa?
     * `true` só para `C2`/`C2_700`; `B0`/`C1`/desconhecido = prévia totalmente
     * desligada (comportamento idêntico à R02).
     */
    fun previewEnabled(strategy: LiveStrategy?): Boolean = when (strategy) {
        is LiveStrategy.VadSegment -> strategy == C2 || strategy == C2_700
        else -> false
    }
}
