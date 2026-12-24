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

    /**
     * Hardware que caracteriza a NPU/HTP nas labels do seletor (inclui "NPU W8A16").
     */
    private fun isHybrid(h: String): Boolean =
        h.lowercase().contains("hybrid") || h.contains("→") || h.contains("->") ||
            h.lowercase().contains("htp-cpu") || h.lowercase().contains("npu-cpu") ||
            h.lowercase().contains("npu→cpu")

    /**
     * INT-2A §2.8 — chave canônica do MODELO para consulta de custo e benchmark.
     *
     * O nome de tela não é identidade: `v3Turbo`, `Large V3 Turbo`,
     * `whisper-large-v3-turbo` e os IDs do catálogo do Whisper
     * (`local.whisper-v3turbo-stream`) apontam para a mesma chave. Modelos de
     * outra família (ex.: `local.n560` do Nemotron) mantêm a própria chave e
     * NUNCA casam com o Whisper.
     */
    fun modelKey(label: String?): String {
        val m = label?.trim()?.lowercase().orEmpty()
        return when {
            m.isEmpty() -> ""
            m.contains("v3turbo") || m.contains("v3 turbo") || m.contains("v3-turbo") ||
                m.contains("large-v3-turbo") || m.contains("large v3 turbo") ||
                m.contains("largev3turbo") -> "v3turbo"
            m.contains("tiny") -> "tiny"
            m.contains("small") -> "small"
            m.contains("base") -> "base"
            else -> m
        }
    }

    /**
     * INT-2A §2.8 — chave canônica da ROTA. Aceita o id do enum
     * (`ort-npu`), o rótulo da tela (`NPU W8A16`, `ORT CPU`) e o nome do
     * benchmark (`local.n560` fica com a própria chave e nunca casa com ORT).
     */
    fun routeKey(label: String?): String {
        val raw = label?.trim()?.lowercase().orEmpty()
        if (raw.isEmpty()) return ""
        val h = raw
        return when {
            h == "ort-cpu" || h == "ort-npu" || h == "ort-hybrid" || h == "whisper.cpp" -> h
            isHybrid(h) -> "ort-hybrid"
            h.contains("ort") && isPureNpu(h) -> "ort-npu"
            h.contains("ort") && (h.contains("cpu") || h.contains("x86")) -> "ort-cpu"
            isPureNpu(h) -> "ort-npu"
            h.contains("whisper.cpp") || h.contains("whisper-cpp") || h == "cpp" -> "whisper.cpp"
            h.contains("cpu") -> "ort-cpu"
            else -> h
        }
    }

    /**
     * INT-2A §2.8 — só vale benchmark do MESMO modelo e da MESMA rota. Um
     * benchmark do Nemotron (`local.n560` + `local.n560`) nunca é aceito para o
     * Whisper, nem o de uma rota serve a outra.
     */
    fun benchmarkMatches(
        pointModelId: String?,
        pointRouteId: String?,
        modelKey: String,
        routeKey: String,
    ): Boolean {
        val m = modelKey(pointModelId)
        val r = routeKey(pointRouteId)
        return m.isNotEmpty() && r.isNotEmpty() && m == modelKey && r == routeKey
    }

    /** `true` quando a rota é a NPU/HTP pura (sem HYBRID), com ou sem prefixo ORT. */
    private fun isPureNpu(h: String): Boolean {
        val v = h.lowercase()
        return !isHybrid(v) && (v.contains("npu") || v.contains("htp") || v.contains("qnn") || v.contains("w8a16"))
    }

    /**
     * Entrada da tabela para o par (modelo, rota); `null` = `NAO_MEDIDO`.
     * Consulta por chaves canônicas (modelo + rota), nunca pelo nome da tela:
     * `v3Turbo`/`Large V3 Turbo` e `ort-npu`/`NPU W8A16` são o mesmo par R1;
     * `v3Turbo` + `ort-hybrid` é o R2 parcial; `small` + `ort-npu` é o SMALL;
     * CPU/NPU→CPU e `tiny`/`base` ficam `NAO_MEDIDO`.
     */
    fun entryFor(modelLabel: String?, hardware: String?): Entry? {
        val m = modelKey(modelLabel)
        val r = routeKey(hardware)
        if (m.isEmpty() || r.isEmpty()) return null
        return when {
            m == "v3turbo" && r == "ort-npu" -> R1
            m == "small" && r == "ort-npu" -> SMALL_NPU
            m == "v3turbo" && r == "ort-hybrid" -> R2_HYBRID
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

/**
 * ASW5M §2.1(c) — **custo R1 medido de uma decodificação** por tamanho de janela
 * (segundos), nos modos mediana e máximo.
 *
 * Até 12 s: tabela ASW3E (`2 s = 0,760 … 12 s = 1,064`). Acima de 12 s: curvas
 * medidas de `decode_s` do aparelho nos recibos ASW5H/ASW5I (tabela
 * `cost-model.json` da ASW5J: 203 tamanhos exatos de 12,02 s a 32 s mais o elo
 * de 64,003438 s = 4,129 s; 16 s: mediana 0,971 / máximo 1,177; 32 s: 1,988 /
 * 2,124). Interpolação linear entre pontos medidos; acima de 64 s, extrapolação
 * pelo último segmento. É a tabela do orçamento do Parar (ASW5M); o default do
 * produto (Mutant.NONE) não a consulta.
 */
object LiveR1DecodeCost {

    /** Tabela ASW3E ≤ 12 s: pares (janela_s, custo_s). */
    private val ASW3E = doubleArrayOf(
        2.0, 0.760, 4.0, 0.835, 6.0, 0.944, 8.0, 0.961, 12.0, 1.064,
    )

    /**
     * Curvas medidas > 12 s: triplas (janela_s, mediana_s, maximo_s) em ordem de
     * janela (203 pontos de 12,02 s a 32,00 s; último ponto 64,003438 s).
     */
    private val MEASURED = doubleArrayOf(
        12.02, 0.554, 0.554, 12.12, 0.83, 0.83, 12.14, 0.868, 0.868,
        12.16, 0.9035, 0.922, 12.18, 0.97, 0.98, 12.22, 0.899, 0.899,
        12.24, 0.835, 0.835, 12.28, 0.872, 0.872, 12.283062, 0.793, 0.793,
        12.3, 1.027, 1.027, 12.30225, 0.926, 0.926, 12.34, 0.887, 0.887,
        12.38, 1.047, 1.047, 12.4, 0.925, 0.959, 12.430875, 0.892, 0.892,
        12.44, 0.875, 0.886, 12.46, 0.83, 0.951, 12.5, 0.709, 0.709,
        12.52, 0.906, 0.906, 12.530875, 0.902, 0.902, 12.56, 0.9039999999999999, 0.95,
        12.58, 0.909, 0.911, 12.6, 0.812, 0.812, 12.62, 0.5765, 0.584,
        12.66, 0.654, 0.654, 12.68, 0.895, 0.914, 12.74, 0.847, 0.964,
        12.78, 0.898, 0.898, 12.786688, 0.797, 0.797, 12.84, 0.903, 0.918,
        12.863062, 0.765, 0.765, 13.0, 0.8565, 0.884, 13.02, 0.901, 0.901,
        13.12, 0.9265, 0.938, 13.16, 0.906, 0.906, 13.186688, 1.822, 1.822,
        13.22, 0.811, 0.811, 13.225438, 0.896, 0.896, 13.230875, 0.953, 0.953,
        13.54, 0.908, 0.908, 13.76, 0.839, 0.839, 13.78, 0.923, 0.924,
        13.82, 1.012, 1.012, 13.88, 0.8725, 0.875, 13.903062, 0.936, 0.936,
        13.96, 0.852, 0.852, 14.0, 0.9295, 1.051, 14.02, 0.94, 0.957,
        14.08, 0.9484999999999999, 1.019, 14.12, 0.957, 0.957, 14.24, 0.939, 0.939,
        14.26, 1.05, 1.05, 14.3, 0.983, 0.983, 14.34, 0.914, 0.914,
        14.4, 0.925, 0.938, 14.42, 0.947, 0.947, 14.443062, 0.624, 0.624,
        14.46, 0.954, 0.982, 14.48, 0.943, 0.943, 14.486688, 0.939, 0.939,
        14.62, 0.912, 0.912, 14.64, 0.9255, 0.988, 14.66, 1.076, 1.076,
        14.78, 0.879, 0.879, 14.783062, 0.912, 0.912, 14.80225, 1.065, 1.065,
        14.82, 0.926, 0.926, 14.84, 0.964, 0.964, 14.86, 0.98, 0.98,
        14.88, 1.024, 1.045, 14.9, 0.947, 0.947, 14.930875, 1.021, 1.021,
        14.94, 0.9345, 0.954, 14.943062, 0.873, 0.873, 15.030875, 1.031, 1.031,
        15.04, 1.019, 1.019, 15.12, 0.943, 0.943, 15.18, 0.954, 1.015,
        15.22, 0.965, 0.965, 15.286688, 0.795, 0.795, 15.34, 0.606, 0.606,
        15.5, 0.5425, 0.553, 15.52, 1.449, 1.449, 15.62, 0.993, 0.993,
        15.686688, 1.025, 1.025, 15.72, 1.074, 1.074, 15.730875, 1.0, 1.0,
        15.82, 1.087, 1.087, 15.88, 0.916, 0.916, 16.0, 0.971, 1.177,
        16.62, 1.052, 1.052, 17.18, 1.003, 1.005, 17.48, 0.9555, 0.964,
        17.530875, 1.188, 1.188, 17.76, 0.555, 0.555, 17.786688, 0.77, 0.77,
        18.0, 1.03, 1.045, 18.186688, 1.117, 1.117, 18.230875, 1.068, 1.068,
        18.42, 1.073, 1.073, 18.48, 1.0615, 1.074, 18.50225, 0.655, 0.655,
        18.52, 1.0630000000000002, 1.102, 18.530875, 0.989, 0.989, 18.54, 1.178, 1.198,
        18.56, 0.912, 1.711, 18.58, 0.971, 1.073, 18.586688, 1.016, 1.016,
        18.62, 1.099, 1.099, 18.74, 1.086, 1.086, 18.78, 0.557, 0.558,
        18.88, 0.979, 0.979, 18.9, 0.989, 0.989, 19.0, 0.898, 0.898,
        19.16, 1.0394999999999999, 1.061, 19.56, 1.111, 1.111, 19.78, 1.1635, 1.18,
        19.82, 1.177, 1.177, 20.0, 1.128, 1.676, 20.030875, 1.168, 1.168,
        20.08, 0.6275, 0.642, 20.22, 1.132, 1.132, 20.286688, 0.975, 0.975,
        20.42, 1.135, 1.135, 20.46, 1.1275, 1.151, 20.686688, 1.134, 1.134,
        20.730875, 1.103, 1.103, 21.00225, 1.197, 1.197, 21.02, 1.087, 1.087,
        21.030875, 1.158, 1.158, 21.04, 0.674, 0.674, 21.06, 1.1105, 1.731,
        21.08, 1.1440000000000001, 1.23, 21.086688, 1.695, 1.695, 21.24, 1.136, 1.136,
        21.38, 0.676, 0.681, 21.5, 1.257, 1.257, 21.76, 1.112, 1.121,
        21.82, 0.623, 0.623, 22.0, 1.193, 1.68, 22.02, 1.554, 1.554,
        22.22, 1.168, 1.168, 22.530875, 1.227, 1.227, 22.68, 0.5794999999999999, 0.594,
        22.786688, 1.149, 1.149, 23.06, 1.1360000000000001, 1.145, 23.186688, 1.36, 1.36,
        23.230875, 1.143, 1.143, 23.50225, 1.232, 1.232, 23.52, 1.605, 1.605,
        23.530875, 1.189, 1.189, 23.54, 1.764, 1.764, 23.56, 1.5645, 1.846,
        23.586688, 1.216, 1.216, 23.72, 0.544, 0.544, 23.74, 1.686, 1.686,
        23.82, 1.236, 1.236, 23.98, 0.6145, 0.644, 24.0, 1.452, 1.749,
        24.02, 1.207, 1.207, 24.396938, 1.86, 1.86, 24.526688, 1.8, 1.8,
        25.030875, 1.289, 1.289, 25.28, 1.287, 1.297, 25.286688, 1.124, 1.124,
        25.52, 1.737, 1.737, 25.62, 1.863, 1.863, 25.686688, 1.24, 1.24,
        25.730875, 1.725, 1.725, 25.82, 1.847, 1.847, 26.0, 1.8025, 1.884,
        26.00225, 1.398, 1.398, 26.030875, 1.274, 1.274, 26.06, 1.523, 1.523,
        26.086688, 1.265, 1.265, 27.026688, 2.009, 2.009, 27.52, 1.859, 1.859,
        27.530875, 1.846, 1.846, 27.62, 1.766, 1.766, 27.786688, 1.688, 1.688,
        28.0, 1.955, 2.035, 28.186688, 1.913, 1.913, 28.230875, 1.695, 1.695,
        28.50225, 1.837, 1.837, 28.530875, 1.744, 1.744, 28.56, 0.575, 0.575,
        28.586688, 1.811, 1.811, 28.645438, 1.863, 1.863, 29.52, 1.938, 1.99,
        29.526688, 2.041, 2.041, 29.86, 1.929, 1.929, 30.0, 1.8905, 2.019,
        30.030875, 1.965, 1.965, 30.286688, 1.763, 1.763, 30.56, 1.962, 1.962,
        30.686688, 1.931, 1.931, 30.730875, 1.666, 1.666, 31.00225, 1.885, 1.885,
        31.030875, 2.017, 2.017, 31.086688, 1.957, 1.957, 31.62, 1.916, 1.916,
        31.72, 2.032, 2.032, 32.0, 1.988, 2.124, 64.003438, 4.129, 4.129,
    )

    private val windows: DoubleArray = DoubleArray(MEASURED.size / 3) { MEASURED[3 * it] }

    /** Custo R1 (s) de uma janela de [windowS] segundos, no modo mediana ou máximo. */
    fun costS(windowS: Double, maxMode: Boolean = true): Double {
        if (windowS <= 2.0) return 0.760
        if (windowS <= 12.0) {
            for (i in 1 until ASW3E.size / 2) {
                val lo = ASW3E[2 * (i - 1)]
                val hi = ASW3E[2 * i]
                if (windowS <= hi) {
                    val ylo = ASW3E[2 * (i - 1) + 1]
                    val yhi = ASW3E[2 * i + 1]
                    return ylo + (yhi - ylo) * (windowS - lo) / (hi - lo)
                }
            }
            return 1.064
        }
        val col = if (maxMode) 2 else 1
        val n = windows.size
        if (windowS <= windows[0]) {
            val x1 = 12.0
            val y1 = 1.064
            val x2 = windows[0]
            val y2 = MEASURED[col]
            return if (x2 <= x1) y2 else y1 + (y2 - y1) * (windowS - x1) / (x2 - x1)
        }
        for (i in 1 until n) {
            if (windowS <= windows[i]) {
                val x0 = windows[i - 1]
                val y0 = MEASURED[3 * (i - 1) + col]
                val x1 = windows[i]
                val y1 = MEASURED[3 * i + col]
                return if (x1 <= x0) y1 else y0 + (y1 - y0) * (windowS - x0) / (x1 - x0)
            }
        }
        val x0 = windows[n - 2]
        val y0 = MEASURED[3 * (n - 2) + col]
        val x1 = windows[n - 1]
        val y1 = MEASURED[3 * (n - 1) + col]
        return y1 + (windowS - x1) * (y1 - y0) / (x1 - x0)
    }
}

/**
 * ASW5M §2.1(c) — **orçamento do Parar** (puro): custo R1 dos elos `FINAL_STOP`
 * (cada um de até 32 s + cadência) que cobrem uma cauda e o maior comprimento
 * de cauda cujo custo pelo máximo cabe em 2,5 s (folga de 0,5 s para o overhead
 * do aparelho sobre o requisito de 3 s).
 */
object LiveStopBudget {

    /** Teto do custo estimado pelo máximo, em milissegundos (2,5 s). */
    const val MAX_COST_MS: Double = 2_500.0

    /** Base do elo final: 32 s (o teto da ASW5J), mais a cadência corrente. */
    const val FINAL_ELO_BASE_MS: Long = 32_000L

    /** Cap do elo final em amostras: 32 s + `stepS` (cadência do governador). */
    fun capSamples(stepS: Double): Long =
        FINAL_ELO_BASE_MS * Pcm.SAMPLES_PER_MS + (stepS * 16_000.0).toLong()

    /** Elos que cobrem [tailSamples] (greedy: cap, cap, …, resto), em amostras. */
    fun elos(tailSamples: Long, capSamples: Long): LongArray {
        if (tailSamples <= 0L || capSamples <= 0L) return LongArray(0)
        val n = ((tailSamples + capSamples - 1L) / capSamples).toInt()
        val out = LongArray(n)
        var rest = tailSamples
        var i = 0
        while (rest > 0L && i < n) {
            val e = minOf(rest, capSamples)
            out[i] = e
            rest -= e
            i++
        }
        return out
    }

    /** Σ custo R1 (modo máximo ou mediana) dos elos `FINAL_STOP` da cauda, em ms. */
    fun finalCostMs(tailSamples: Long, capSamples: Long, maxMode: Boolean = true): Double {
        var sum = 0.0
        for (e in elos(tailSamples, capSamples)) sum += LiveR1DecodeCost.costS(e / 16_000.0, maxMode) * 1000.0
        return sum
    }

    private val allowedCache = HashMap<Long, Long>()

    /**
     * Maior cauda (amostras, grão de 1 ms) cujo custo máximo dos elos cabe em
     * [MAX_COST_MS] com o cap dado. Com a tabela medida o resultado é `capSamples`
     * (um elo): 32 s + cadência custa 2,202/2,234/2,281 s pelo máximo; qualquer
     * segundo elo eleva o total a ≥ 2,962 s (acima de 2,5 s).
     */
    fun allowedTailSamples(capSamples: Long, maxMode: Boolean = true): Long {
        val key = if (maxMode) capSamples else -capSamples
        allowedCache[key]?.let { return it }
        var ms = capSamples / Pcm.SAMPLES_PER_MS
        while (ms > 0L && finalCostMs(ms * Pcm.SAMPLES_PER_MS, capSamples, maxMode) > MAX_COST_MS) ms -= 1L
        val out = ms * Pcm.SAMPLES_PER_MS
        allowedCache[key] = out
        return out
    }
}
