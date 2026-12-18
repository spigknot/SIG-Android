package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW5C §2.2 — **custo de referência por rota e modelo**, versionado no app.
 *
 * O defeito da ASW5B: a tabela associava `R1` a `tiny`/`base` com **900 ms**
 * (origem "arquivo de 12 s, CPU") e deixava `v3Turbo` como `NAO_MEDIDO`. No
 * PJA110 o R1 é o **whisper-large-v3-turbo na NPU W8A16**: o decode quente de
 * 12 s mediu **máximo 1 131 ms** na ASW3B (16 posições) e 1 064–1 124 ms sob
 * carga (ASW3C/ASW3D). `tiny` e `base` não têm custo por janela medido nessas
 * rotas: R5 ficou bloqueado pela térmica na ASW3B e R6/R7 não foram medidos.
 *
 * Regra desta tabela:
 * 1. **Benchmark** existente (medido no aparelho) **substitui** a referência —
 *    é o dado do usuário, não o nosso.
 * 2. Sem benchmark, vale a **referência versionada** abaixo, com origem
 *    declarada na tela (`Origem do custo: ...`).
 * 3. Rota/modelo fora da tabela = `NAO_MEDIDO`: custo 0 (nenhum perfil é
 *    escondido por um número inventado) e a tela diz isso.
 * 4. Entrada parcial (R2 HYBRID) só publica o número **declarada como parcial**.
 *
 * A tabela é pequena DE PROPÓSITO: cada número publicado aqui foi medido no
 * PJA110 e é citado com a rodada de origem. Acrescentar entrada sem medição é
 * proibido.
 */
object LiveRouteReferenceCost {

    /** Versão da tabela; sobe a cada número novo medido (viaja na origem). */
    const val VERSION: String = "asw3b-asw3c/2"

    /**
     * Uma referência de custo de UMA janela.
     *
     * @param decodeMsPerWindow custo de decodificar uma janela na rota.
     * @param windowSeconds janela em que o custo foi medido (todas as entradas
     *   atuais são de 12 s — a janela do caminho ao vivo).
     * @param origin rodada/medição que produziu o número (vai para a tela).
     * @param partial `true` = dado parcial declarado (ex.: R2 HYBRID estourou a
     *   linha de 1,4 s em uma das posições de 12 s da ASW3B).
     */
    data class Entry(
        val key: String,
        val decodeMsPerWindow: Long,
        val windowSeconds: Long,
        val origin: String,
        val partial: Boolean = false,
    )

    /**
     * R1 = `whisper-large-v3-turbo` + NPU/HTP **W8A16** — ASW3B. O decode quente
     * de 12 s mediu **máximo 1 131 ms** (16 posições; critério da ASW3B ≤ 1 400
     * ms). Sob carga, a ASW3C registrou perfil plano até 4 min 20 s com mediana
     * 826 ms e máximo 1 064 ms; a ASW3D viu 1 124 ms. 1 131 ms cabe nos passos
     * do Rápido (1 250 ms), do Equilibrado (1 750 ms) e do Longo (2 500 ms).
     *
     * A mediana de 826 ms da ASW3C fica como informação de origem; o número da
     * tabela é o máximo medido, que é o que decide a disponibilidade do perfil.
     */
    val R1: Entry = Entry(
        key = "R1",
        decodeMsPerWindow = 1_131L,
        windowSeconds = 12L,
        origin = "ASW3B — R1 whisper-large-v3-turbo NPU/HTP W8A16: máximo de 1 131 ms em 12 s " +
            "(16 posições, PJA110); ASW3C sob carga: mediana 826 ms, máximo 1 064 ms",
    )

    /**
     * `small` na NPU (HTP) — ASW3C: máximo de **2 693 ms** em 12 s (2 481–2 693 ms,
     * 9 janelas quentes; PJA110). Não cabe no passo do Rápido (1 250 ms) nem no
     * do Equilibrado (1 750 ms); só o Longo (2 500 ms) também não cabe — por
     * isso a tela declara o motivo com os dois números.
     */
    val SMALL_NPU: Entry = Entry(
        key = "small-npu",
        decodeMsPerWindow = 2_693L,
        windowSeconds = 12L,
        origin = "ASW3C — small NPU/HTP: máximo de 2 693 ms em 12 s (2 481–2 693 ms, 9 janelas, PJA110)",
    )

    /**
     * R2 = `whisper-large-v3-turbo` + HYBRID (NPU→CPU) — ASW3B **parcial**:
     * 1 598 ms em 12 s (W12-MEIO) e 1 408 ms em W12-INICIO; a rota estourou a
     * linha de 1,4 s nessas duas posições e ficou 15–40 % mais cara que o R1.
     * Só entra na tabela porque é declarada **parcial** (o número é medido, não
     * extrapolado).
     */
    val R2_HYBRID: Entry = Entry(
        key = "R2-hybrid",
        decodeMsPerWindow = 1_598L,
        windowSeconds = 12L,
        origin = "ASW3B — R2 whisper-large-v3-turbo NPU→CPU, PARCIAL: 1 598 ms em 12 s " +
            "(W12-MEIO; 1 408 ms em W12-INICIO; estourou a linha de 1,4 s)",
        partial = true,
    )

    /** Hardware que caracteriza a NPU/HTP nas labels do seletor (inclui "NPU W8A16"). */
    private fun isHybrid(h: String): Boolean =
        h.lowercase().contains("hybrid") || h.contains("→") || h.contains("->") ||
            h.lowercase().contains("htp-cpu") || h.lowercase().contains("npu-cpu") ||
            h.lowercase().contains("npu→cpu")

    private fun isPureNpu(h: String): Boolean {
        val v = h.lowercase()
        return !isHybrid(v) && (v.contains("npu") || v.contains("htp") || v.contains("qnn") || v.contains("w8a16"))
    }

    /**
     * Modelo normalizado. Os rótulos do seletor são `v3Turbo`/`small`; o
     * catálogo ORT e os relatórios usam `whisper-large-v3-turbo`/`whisper-small`.
     * `tiny`/`base` NÃO entram em nenhuma rota medida (`NAO_MEDIDO`).
     */
    private fun normalizeModel(label: String?): String {
        val m = label?.trim()?.lowercase().orEmpty()
        return when {
            m.isEmpty() -> ""
            m == "v3turbo" || m.contains("large-v3-turbo") || m.contains("largev3turbo") -> "v3turbo"
            m.contains("small") -> "small"
            else -> m.trim()
        }
    }

    /**
     * Entrada da tabela para o par (modelo, hardware); `null` = `NAO_MEDIDO`.
     * A ordem importa: `small` + NPU e `v3Turbo` + NPU são os casos medidos;
     * `v3Turbo` + HYBRID só vale como R2 parcial; CPU/NPU→CPU e `tiny`/`base`
     * ficam `NAO_MEDIDO`.
     */
    fun entryFor(modelLabel: String?, hardware: String?): Entry? {
        val m = normalizeModel(modelLabel)
        val h = hardware?.trim()?.lowercase().orEmpty()
        if (m.isEmpty() || h.isEmpty()) return null
        return when {
            m == "v3turbo" && isPureNpu(h) -> R1
            m == "small" && isPureNpu(h) -> SMALL_NPU
            m == "v3turbo" && isHybrid(h) -> R2_HYBRID
            else -> null
        }
    }

    /**
     * Custo de referência puro, com a origem declarada. `NAO_MEDIDO` devolve
     * custo 0 — nenhum perfil é escondido por um número que não foi medido.
     */
    fun reference(modelLabel: String?, hardware: String?): LiveRouteCost {
        val e = entryFor(modelLabel, hardware) ?: return LiveRouteCost(0L, "NAO_MEDIDO")
        val kind = if (e.partial) "referência parcial" else "referência"
        return LiveRouteCost(e.decodeMsPerWindow, "$kind ${e.origin} (tabela $VERSION)", capMsFor(e, hardware))
    }

    /**
     * ASW5E §2.1 — a política do teto de 12 s foi **abandonada** pelo critério
     * de qualidade (G2 +0,185 e G3 +0,184 de ΔWER micro; ver relatório ASW5E).
     * Nenhuma rota herda o teto automaticamente; `maxWindowMs` continua no
     * contrato apenas para experimentos explícitos do harness.
     */
    private fun capMsFor(entry: Entry, hardware: String?): Long? = null

    private fun capMsFor(modelLabel: String?, hardware: String?): Long? {
        val e = entryFor(modelLabel, hardware) ?: return null
        return capMsFor(e, hardware)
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
        val cap = capMsFor(modelLabel, hardware)
        if (benchmarkMs != null && benchmarkMs > 0L) {
            val src = benchmarkSource?.takeIf { it.isNotBlank() } ?: "streaming persistido"
            return LiveRouteCost(benchmarkMs, "benchmark $src", cap)
        }
        return reference(modelLabel, hardware).copy(maxWindowMs = cap)
    }
}
