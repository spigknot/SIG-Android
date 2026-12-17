package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW5B §2.6 — **custo de referência por rota e modelo**, versionado no app.
 *
 * O defeito da ASW5: a disponibilidade dos perfis dependia SÓ do benchmark de
 * streaming persistido. No aparelho esse arquivo estava vazio, então o custo
 * caía em `0 ms` ("sem benchmark") e **todos** os perfis apareciam disponíveis —
 * o "Rápido" nunca ficava indisponível, mesmo com a rota `small` NPU que leva
 * ~2,7 s por janela de 12 s.
 *
 * Regra desta tabela:
 * 1. **Benchmark** existente (medido no aparelho) **substitui** a referência —
 *    é o dado do usuário, não o nosso.
 * 2. Sem benchmark, vale a **referência versionada** abaixo, com origem
 *    declarada na tela (`Origem do custo: ...`).
 * 3. Rota/modelo fora da tabela = `NAO_MEDIDO`: custo 0 (nenhum perfil é
 *    escondido por um número inventado) e a tela diz isso.
 *
 * A tabela é pequena DE PROPÓSITO: cada número publicado aqui foi medido no
 * PJA110 e é citado com a rodada de origem. Acrescentar entrada sem medição é
 * proibido.
 */
object LiveRouteReferenceCost {

    /** Versão da tabela; sobe a cada número novo medido (viaja na origem). */
    const val VERSION: String = "asw3c-asw3d/1"

    /**
     * Uma referência de custo de UMA janela.
     *
     * @param decodeMsPerWindow custo de decodificar uma janela na rota.
     * @param windowSeconds janela em que o custo foi medido (todas as entradas
     *   atuais são de 12 s — a janela do caminho ao vivo).
     * @param origin rodada/medição que produziu o número (vai para a tela).
     */
    data class Entry(
        val key: String,
        val decodeMsPerWindow: Long,
        val windowSeconds: Long,
        val origin: String,
    )

    /**
     * R1 (whisper em arquivo de 12 s, CPU) — ASW3C/ASW3D. É a rota rápida de
     * referência: 0,9 s por janela cabe no passo do Rápido (1,25 s).
     */
    val R1: Entry = Entry(
        key = "R1",
        decodeMsPerWindow = 900L,
        windowSeconds = 12L,
        origin = "ASW3C/ASW3D — R1 arquivo 12 s (PJA110)",
    )

    /**
     * `small` na NPU (HTP) — ASW3C: ~2,7 s para 12 s de áudio. Não cabe no passo
     * do Rápido (1,25 s) nem no do Equilibrado (1,75 s); só o Longo (2,5 s)
     * também não cabe — por isso a tela declara o motivo com os dois números.
     */
    val SMALL_NPU: Entry = Entry(
        key = "small-npu",
        decodeMsPerWindow = 2_700L,
        windowSeconds = 12L,
        origin = "ASW3C — small NPU ~2,7 s em 12 s (PJA110)",
    )

    /**
     * Modelos whisper da rota R1 medida (os leves: `tiny`/`base`). `small` NPU
     * tem entrada própria e os grandes (`v3Turbo`) ficam `NAO_MEDIDO` — não se
     * publica número que não foi medido nessa rota.
     */
    private val R1_MODELS = setOf("tiny", "base")

    /** Hardware que caracteriza a NPU/HTP nas labels do seletor. */
    private fun isNpu(hardware: String?): Boolean {
        val h = hardware?.lowercase().orEmpty()
        return h.contains("npu") || h.contains("htp") || h.contains("qnn")
    }

    /**
     * Entrada da tabela para o par (modelo, hardware); `null` = `NAO_MEDIDO`.
     * A ordem importa: `small` + NPU é o caso medido da ASW3C.
     */
    fun entryFor(modelLabel: String?, hardware: String?): Entry? {
        val m = modelLabel?.trim()?.lowercase().orEmpty()
        if (m.isEmpty()) return null
        if (m == "small" && isNpu(hardware)) return SMALL_NPU
        if (m in R1_MODELS) return R1
        return null
    }

    /**
     * Custo de referência puro, com a origem declarada. `NAO_MEDIDO` devolve
     * custo 0 — nenhum perfil é escondido por um número que não foi medido.
     */
    fun reference(modelLabel: String?, hardware: String?): LiveRouteCost {
        val e = entryFor(modelLabel, hardware) ?: return LiveRouteCost(0L, "NAO_MEDIDO")
        return LiveRouteCost(e.decodeMsPerWindow, "referência ${e.origin} (tabela $VERSION)")
    }

    /**
     * Custo efetivo da rota: benchmark medido, quando existe; senão a
     * referência versionada; senão `NAO_MEDIDO`.
     *
     * @param benchmarkMs latência de uma janela medida no aparelho (`null`/0 = sem).
     * @param benchmarkSource descrição do benchmark (modelo e contexto).
     */
    fun resolve(
        modelLabel: String?,
        hardware: String?,
        benchmarkMs: Long? = null,
        benchmarkSource: String? = null,
    ): LiveRouteCost {
        if (benchmarkMs != null && benchmarkMs > 0L) {
            val src = benchmarkSource?.takeIf { it.isNotBlank() } ?: "streaming persistido"
            return LiveRouteCost(benchmarkMs, "benchmark $src")
        }
        return reference(modelLabel, hardware)
    }
}
