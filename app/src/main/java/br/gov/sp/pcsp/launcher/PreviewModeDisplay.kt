package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRecord
import br.gov.sp.pcsp.launcher.livestream.PreviewBlockState

/**
 * ASW7E3 §2.1/§2.4 — composição da TELA do "Streaming emulado" por ESTADO DE
 * BLOCO, sem contagem de palavras.
 *
 * A ordem é fixa:
 * 1. texto final dos blocos resolvidos (`SUCCESS`/`NO_SPEECH`; `PARTIAL`/
 *    `FAILED`/`CANCELLED` saem com o marcador `[PARCIAL mm:ss-mm:ss]` da
 *    trilha final), em estilo normal;
 * 2. última hipótese dos blocos fechados que esperam transcrição
 *    (`PENDING`/`IN_FLIGHT`/`CONCLUDING`), em estilo provisório;
 * 3. hipótese do bloco aberto (ainda sem registro na trilha), em estilo
 *    provisório.
 *
 * A fronteira final × provisório é o ESTADO do bloco: nenhuma palavra é
 * descartada da prévia por contagem. Cada passada substitui a hipótese do
 * MESMO bloco (chave = início absoluto em amostras); a prévia nunca entra em
 * [br.gov.sp.pcsp.launcher.livestream.PreviewBlockFinalTrack.exportText].
 *
 * Em conclusão (T2, `inConclusion = true`) o aviso [CONCLUSION_NOTICE] é
 * devolvido junto do texto; as marcas de parcial vêm da própria trilha final.
 * A proteção do texto editado pelo usuário fica na Activity, que só chama esta
 * composição quando a tela não foi editada.
 *
 * Seam puro, sem Android, determinístico.
 */
object PreviewModeDisplay {

    /** Aviso exibido enquanto a conclusão pós-terminal (T2) está em curso. */
    const val CONCLUSION_NOTICE: String = "texto final em conclusão"

    data class Composed(
        val fullText: String,
        val finalText: String,
        val provisionalText: String,
        /** Fronteira do estilo normal em [fullText]; `finalText.length`. */
        val finalEndOffset: Int,
        val provisionalStartOffset: Int,
        val provisionalEndOffset: Int,
        /** Aviso de "texto final em conclusão" (ASW7A2 §2.4), ou `null`. */
        val notice: String? = null,
    ) {
        val hasProvisional: Boolean get() = provisionalEndOffset > provisionalStartOffset
    }

    /** Bloco com desfecho final na trilha (não espera mais transcrição). */
    fun isResolved(state: PreviewBlockState): Boolean = when (state) {
        PreviewBlockState.SUCCESS,
        PreviewBlockState.NO_SPEECH,
        PreviewBlockState.PARTIAL,
        PreviewBlockState.FAILED,
        PreviewBlockState.CANCELLED -> true

        PreviewBlockState.PENDING,
        PreviewBlockState.IN_FLIGHT,
        PreviewBlockState.CONCLUDING -> false
    }

    /**
     * Compõe a tela a partir dos blocos da trilha e das hipóteses do motor de
     * prévia do bloco aberto.
     *
     * @param blocks trilha final em ordem de fechamento.
     * @param hypotheses última hipótese por INÍCIO do bloco (amostras absolutas).
     * @param openBlockStart início do bloco aberto (amostras); `null` quando o
     *   chamador não quer exibir bloco aberto (ex.: conclusão sem áudio novo).
     * @param showOpenBlock `false` desliga só a hipótese do bloco aberto.
     */
    fun compose(
        blocks: List<PreviewBlockRecord>,
        hypotheses: Map<Long, String>,
        openBlockStart: Long? = null,
        showOpenBlock: Boolean = true,
        inConclusion: Boolean = false,
    ): Composed {
        val finalParts = ArrayList<String>()
        val provisionalParts = ArrayList<String>()
        for (b in blocks) {
            if (isResolved(b.state)) {
                val piece = displayPiece(b)
                if (piece.isNotBlank()) finalParts.add(piece)
            } else {
                // A última decodificação parcial de um bloco em voo (turno do
                // Parar) é a hipótese mais recente que existe para ele.
                val hypothesis = clean(hypotheses[b.wsSample]).ifBlank { clean(b.text) }
                if (hypothesis.isNotBlank()) provisionalParts.add(hypothesis)
            }
        }
        if (showOpenBlock && openBlockStart != null) {
            val open = clean(hypotheses[openBlockStart])
            if (open.isNotBlank()) provisionalParts.add(open)
        }
        val finalText = clean(finalParts.joinToString(" "))
        val provisional = clean(provisionalParts.joinToString(" "))
        val full = when {
            finalText.isEmpty() -> provisional
            provisional.isEmpty() -> finalText
            else -> "$finalText $provisional"
        }
        val finalEnd = finalText.length.coerceAtMost(full.length)
        val provStart = when {
            provisional.isEmpty() -> full.length
            finalText.isEmpty() -> 0
            else -> finalEnd + 1
        }
        return Composed(
            fullText = full,
            finalText = finalText,
            provisionalText = provisional,
            finalEndOffset = finalEnd,
            provisionalStartOffset = provStart.coerceIn(0, full.length),
            provisionalEndOffset = full.length,
            notice = if (inConclusion) CONCLUSION_NOTICE else null,
        )
    }

    /** Peça visível de um bloco RESOLVIDO (mesmo formato do marcador da trilha). */
    private fun displayPiece(b: PreviewBlockRecord): String {
        val text = clean(b.text)
        return when (b.state) {
            PreviewBlockState.SUCCESS, PreviewBlockState.NO_SPEECH -> text
            PreviewBlockState.PARTIAL, PreviewBlockState.FAILED, PreviewBlockState.CANCELLED -> {
                val from = if (b.done) b.wsSample else maxOf(b.wsSample, b.decodedUntilSample)
                val marker = "[PARCIAL ${clock(from)}-${clock(b.weSample)}]"
                if (text.isBlank()) marker else "$text $marker"
            }
            PreviewBlockState.PENDING, PreviewBlockState.IN_FLIGHT, PreviewBlockState.CONCLUDING ->
                error("bloco aberto não é peça final: ${b.state}")
        }
    }

    private fun clean(s: String?): String = (s ?: "").trim().replace(Regex("\\s+"), " ")

    private fun clock(sample: Long): String {
        var s = sample / 16_000L
        val h = s / 3600L
        s %= 3600L
        val m = s / 60L
        val sec = s % 60L
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(java.util.Locale.US, "%02d:%02d", m, sec)
    }
}
