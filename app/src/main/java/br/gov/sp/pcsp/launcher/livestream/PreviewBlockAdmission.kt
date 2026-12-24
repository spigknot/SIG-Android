package br.gov.sp.pcsp.launcher.livestream

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * INT-1 §3.4 (base ASW7A2 §2.2) — **admissão de rota** do modo "ao vivo como
 * prévia" (Streaming emulado).
 *
 * Função PURA, reutilizável pela tela de Configurações: `(modelo, rota, custo
 * medido) → disponível ou indisponível com motivo e fonte`. Não elege padrão
 * nem troca rota silenciosamente; quem chama decide pelo modelo e pela rota
 * que o usuário escolheu.
 *
 * Critério pré-registrado (inalterado para as rotas já medidas): um bloco
 * C20-X0 de 20 s só é admitido na rota se houver custo MÁXIMO MEDIDO para
 * (modelo, rota) e ele couber com folga na fala:
 * - `custo(20 s) ≤ 0,5 × 20 s = 10 s`; e
 * - `custo(20 s) ≤ 2,5 s` (para que o Parar caiba no orçamento de 3 s).
 *
 * INT-3A §2.3 — **rota `whisper.cpp`**: o limite de 2,5 s por bloco vinha do
 * Parar em 3 s; no `whisper.cpp` o Parar pode responder "em conclusão" (T2
 * ≤ 10 s, critério do §2.2), então o limite dessa rota passa a ser o orçamento
 * do T2 ([MAX_COST_CONCLUSION_S] = 10 s) e o custo máximo medido entra com
 * medida e fonte. As demais rotas mantêm o limite de 2,5 s.
 *
 * Matriz da INT-1 (ASW7E4 §4.3 P8 + ASW7E3 §3.6 + ASW6B5 §5/§2.5):
 * - Tiny × ORT CPU 0,920 s / ORT NPU 0,514 s → disponíveis, medidos só por bloco;
 * - Base × ORT CPU 1,476 s / ORT NPU 0,732 s → disponíveis, medidos só por bloco;
 * - Small × ORT CPU 3,442 s → indisponível (> 2,5 s); Small × ORT NPU 2,001 s →
 *   disponível, medido só por bloco;
 * - Large V3 Turbo × whisper.cpp 68,31 s e × ORT CPU 9,299 s → indisponíveis;
 *   × ORT NPU 1,553 s e × ORT HYBRID 1,509 s → disponíveis, medidos só por bloco.
 *   O HYBRID tem aquecimento de 7,5 s (risco para sessões curtas, anotado no motivo).
 * - Não medidos (4 pares): Tiny/Base × ORT HYBRID e Small × whisper.cpp/ORT HYBRID.
 *
 * **INT-3A §2 (medições novas no PC):** Base × whisper.cpp = 6,38 s no bloco
 * de 20 s (sessão inteira medida: 3×N1-A + 3×LONG-300S, variante C sem prévia);
 * Tiny × whisper.cpp = 5,77 s no bloco de 20 s (medido só por bloco). Small ×
 * whisper.cpp e Turbo continuam fora (Small sem medida; Turbo 68,31 s).
 *
 * **Sessão inteira medida:** Base × whisper.cpp (INT-3A) e Large V3 Turbo ×
 * ORT NPU (ASW7E4 S2 LONG-300S). Nos demais pares disponíveis o motivo diz
 * "medido só por bloco" (o campo [PreviewBlockCostMeasurement.sessionMeasured]
 * carrega o fato). Rota fora ou não medida continua usando o streaming direto.
 *
 * Sem Android, sem I/O e sem relógio.
 */
enum class PreviewBlockModel(val id: String, val label: String) {
    TINY("tiny", "Tiny"),
    BASE("base", "Base"),
    SMALL("small", "Small"),
    LARGE_V3_TURBO("v3Turbo", "Large V3 Turbo"),
    ;

    companion object {
        fun fromLabel(label: String?): PreviewBlockModel? {
            val v = label?.trim()?.lowercase(Locale.ROOT) ?: return null
            if (v.isEmpty()) return null
            return when {
                v == "tiny" || v.contains("tiny") -> TINY
                v == "base" || v.contains("base") -> BASE
                v == "small" || v.contains("small") -> SMALL
                v == "v3turbo" || v.contains("large-v3-turbo") || v.contains("large v3 turbo") ||
                    v.contains("largev3turbo") -> LARGE_V3_TURBO
                else -> null
            }
        }
    }
}

/** Rota efetiva do motor (uma por escolha; nunca há troca silenciosa). */
enum class PreviewBlockRoute(val id: String, val label: String) {
    WHISPER_CPP("whisper.cpp", "whisper.cpp"),
    ORT_CPU("ort-cpu", "ORT CPU"),
    ORT_NPU("ort-npu", "ORT NPU"),
    ORT_HYBRID("ort-hybrid", "ORT HYBRID"),
    ;

    companion object {
        /** Traduz a seleção da tela (motor ORT ligado/desligado + hardware efetivo). */
        fun fromSelection(ortEnabled: Boolean, hardwareLabel: String?): PreviewBlockRoute {
            if (!ortEnabled) return WHISPER_CPP
            val h = hardwareLabel?.trim()?.uppercase(Locale.ROOT).orEmpty()
            return when {
                h == "NPU" || h == "HTP" -> ORT_NPU
                h.contains("CPU") && h != "CPU" -> ORT_HYBRID
                h == "HYBRID" || h.contains("NPU") && h.contains("CPU") -> ORT_HYBRID
                else -> ORT_CPU
            }
        }
    }
}

/** Custo medido de um bloco C20-X0 (20 s) na rota; `null` = não medido. */
data class PreviewBlockCostMeasurement(
    val model: PreviewBlockModel,
    val route: PreviewBlockRoute,
    val cost20sMaxS: Double?,
    val source: String?,
    /** `true` só quando houve sessão inteira medida (hoje: Turbo × ORT NPU). */
    val sessionMeasured: Boolean = false,
    /** Risco/qualificação do custo (ex.: aquecimento do HYBRID). */
    val note: String? = null,
)

/** Estado da decisão de admissão. */
enum class PreviewBlockAdmissionStatus { DISPONIVEL, INDISPONIVEL, NAO_MEDIDO }

/** Decisão completa: status, motivo para a tela, custo e fonte. */
data class PreviewBlockAdmission(
    val model: PreviewBlockModel?,
    val route: PreviewBlockRoute?,
    val status: PreviewBlockAdmissionStatus,
    val available: Boolean,
    val reason: String,
    val cost20sMaxS: Double?,
    val source: String?,
    /** `true` quando a sessão inteira foi medida para (modelo, rota). */
    val sessionMeasured: Boolean = false,
    /** Qualificação/risco do custo (ex.: aquecimento do HYBRID). */
    val note: String? = null,
) {
    /** Texto pronto para a tela/recibo: motivo + fonte do custo. */
    fun displayText(): String = if (source.isNullOrBlank()) reason else "$reason (fonte: $source)"
}

object PreviewBlockRouteAdmission {
    /** Duração do bloco de referência (C20-X0, teto do segmentador). */
    const val PROBE_DURATION_S: Double = 20.0
    /** Custo máximo admitido como fração da duração do bloco (metade). */
    const val MAX_COST_FRACTION: Double = 0.5
    /** Custo máximo admitido para o bloco de 20 s (cabe no orçamento do Parar). */
    const val MAX_COST_S: Double = 2.5
    /**
     * INT-3A §2.3 — custo máximo admitido na rota `whisper.cpp`, onde o Parar
     * pode responder "em conclusão": o bloco tem de caber no orçamento do T2
     * (≤ 10 s depois do Parar, critério §2.2).
     */
    const val MAX_COST_CONCLUSION_S: Double = 10.0

    private val symbols = DecimalFormatSymbols(Locale.forLanguageTag("pt-BR"))
    private val fmt = DecimalFormat("0.###", symbols)

    /**
     * Custo máximo medido por (modelo, rota); lista completa dos 16 pares.
     * Fontes: ASW7E4 §4.3 (P8 no PJA110), ASW7E3 §3.6 (P8) e ASW6B5 §5/§2.5.
     */
    val measurements: List<PreviewBlockCostMeasurement> = buildList {
        for (m in PreviewBlockModel.entries) {
            for (r in PreviewBlockRoute.entries) {
                val (cost, source, session, note) = when {
                    m == PreviewBlockModel.TINY && r == PreviewBlockRoute.ORT_CPU ->
                        Medida(
                            0.920,
                            "ASW7E4 §4.3 — P8, bloco A-025 (19,32 s): 0,920 s; aquecimento A-020 1,477 s",
                        )
                    m == PreviewBlockModel.TINY && r == PreviewBlockRoute.ORT_NPU ->
                        Medida(
                            0.514,
                            "ASW7E4 §4.3 — P8, bloco A-025 (19,32 s): 0,514 s; aquecimento A-020 0,946 s",
                        )
                    m == PreviewBlockModel.BASE && r == PreviewBlockRoute.ORT_CPU ->
                        Medida(
                            1.476,
                            "ASW7E4 §4.3 — P8, bloco A-025 (19,32 s): 1,476 s; aquecimento A-020 2,125 s",
                        )
                    m == PreviewBlockModel.BASE && r == PreviewBlockRoute.ORT_NPU ->
                        Medida(
                            0.732,
                            "ASW7E4 §4.3 — P8, bloco A-025 (19,32 s): 0,732 s; aquecimento A-020 1,194 s",
                        )
                    m == PreviewBlockModel.SMALL && r == PreviewBlockRoute.ORT_CPU ->
                        Medida(
                            3.442,
                            "ASW7E4 §4.3 — P8, bloco A-025 (19,32 s): 3,442 s (> 2,5 s; rota encerrada)",
                        )
                    m == PreviewBlockModel.SMALL && r == PreviewBlockRoute.ORT_NPU ->
                        Medida(
                            2.001,
                            "ASW7E4 §4.3 — P8, bloco A-025 (19,32 s): 2,001 s; aquecimento fora do cálculo",
                        )
                    m == PreviewBlockModel.LARGE_V3_TURBO && r == PreviewBlockRoute.WHISPER_CPP ->
                        Medida(
                            68.31,
                            "ASW6B5 §2.5 — whisper.cpp Turbo F16 CPU (r8fa, N1-A: " +
                                "183,481 s de parede / 53,720 s de áudio = 3,415× ⇒ 68,31 s por 20 s)",
                        )
                    // INT-3A §2 — medições novas no PC (4 threads, ggml-base.bin,
                    // contexto completo, `whisper-cli.exe`, Silero real na porta).
                    m == PreviewBlockModel.BASE && r == PreviewBlockRoute.WHISPER_CPP ->
                        Medida(
                            6.38,
                            "INT-3A §2 — bloco de 20 s (LONG-300S 100–120 s) no PC: 6,38 s; " +
                                "máx. por bloco nas 6 execuções da variante C (18,9–19,1 s): 7,37 s; " +
                                "sessão inteira: 3×N1-A + 3×LONG-300S (sem prévia)",
                            session = true,
                        )
                    m == PreviewBlockModel.TINY && r == PreviewBlockRoute.WHISPER_CPP ->
                        Medida(
                            5.77,
                            "INT-3A §2.3 — bloco de 20 s (LONG-300S 100–120 s) no PC, " +
                                "ggml-tiny.bin: 5,77 s (medido só por bloco; sessão inteira não medida)",
                        )
                    m == PreviewBlockModel.LARGE_V3_TURBO && r == PreviewBlockRoute.ORT_CPU ->
                        Medida(
                            9.299,
                            "ASW7E3 §3.6 — P8, blocos 11,855; 9,299; 9,004; 8,358; 8,143 s " +
                                "(mediana 9,004; máx. 11,855; 5/6; o ponto fixado nesta rodada é 9,299 s)",
                        )
                    m == PreviewBlockModel.LARGE_V3_TURBO && r == PreviewBlockRoute.ORT_NPU ->
                        Medida(
                            1.553,
                            "ASW6B5 §5 — coleta C20-X0 arquivo (36 blocos, LARGE V3 TURBO, " +
                                "ORT NPU W8A16): máximo 1,553 s (mediana 0,672 s); " +
                                "sessão inteira: ASW7E4 §4.2 S2 (LONG-300S)",
                            session = true,
                        )
                    m == PreviewBlockModel.LARGE_V3_TURBO && r == PreviewBlockRoute.ORT_HYBRID ->
                        Medida(
                            1.509,
                            "ASW7E4 §4.3 — P8, bloco A-025 (19,32 s): 1,509 s; aquecimento A-020 7,533 s",
                            note = "aquecimento de 7,5 s: sessões curtas pagam esse custo",
                        )
                    else -> Medida(null, null)
                }
                add(PreviewBlockCostMeasurement(m, r, cost, source, session, note))
            }
        }
    }

    private data class Medida(
        val cost: Double?,
        val source: String?,
        val session: Boolean = false,
        val note: String? = null,
    )

    fun measurementFor(model: PreviewBlockModel, route: PreviewBlockRoute): PreviewBlockCostMeasurement? =
        measurements.firstOrNull { it.model == model && it.route == route }

    /**
     * Decisão pura para (modelo, rota). Sem custo medido ou fora do critério,
     * `available=false` com o motivo exigido; nunca infere custo nem padrão.
     */
    fun decide(model: PreviewBlockModel?, route: PreviewBlockRoute?): PreviewBlockAdmission {
        if (model == null || route == null) return decideWithCost(model, route, null, null)
        val measurement = measurementFor(model, route)
        return decideWithCost(
            model, route, measurement?.cost20sMaxS, measurement?.source,
            measurement?.sessionMeasured ?: false, measurement?.note,
        )
    }

    /**
     * Núcleo puro do critério com custo/fonte injetados — usado pelos testes
     * de limite (`custo ≤ 2,5 s` e `custo ≤ 0,5 × 20 s`) e pela decisão real.
     *
     * Nos pares disponíveis sem sessão inteira medida, o motivo acrescenta
     * "medido só por bloco"; [note] (se houver) também entra no motivo.
     */
    internal fun decideWithCost(
        model: PreviewBlockModel?,
        route: PreviewBlockRoute?,
        cost20sMaxS: Double?,
        source: String?,
        sessionMeasured: Boolean = false,
        note: String? = null,
    ): PreviewBlockAdmission {
        if (model == null || route == null || cost20sMaxS == null || source.isNullOrBlank()) {
            return PreviewBlockAdmission(
                model, route, PreviewBlockAdmissionStatus.NAO_MEDIDO, false,
                "indisponível: custo não medido nesta rota", null, null,
            )
        }
        val cost = cost20sMaxS
        val costText = fmt.format(cost)
        val limitByDuration = MAX_COST_FRACTION * PROBE_DURATION_S
        // INT-3A §2.3 — só a rota whisper.cpp usa o orçamento do T2 (Parar "em
        // conclusão"); as demais mantêm o limite de 2,5 s.
        val limitByStop = if (route == PreviewBlockRoute.WHISPER_CPP) {
            MAX_COST_CONCLUSION_S
        } else {
            MAX_COST_S
        }
        val ok = cost <= limitByStop && cost <= limitByDuration
        return if (ok) {
            val qualificadores = buildList {
                if (!sessionMeasured) add("medido só por bloco")
                if (!note.isNullOrBlank()) add(note)
            }
            val motivo = "bloco de 20 s custa $costText s nesta rota" +
                if (qualificadores.isEmpty()) "" else
                    " (" + qualificadores.joinToString("; ") + ")"
            PreviewBlockAdmission(
                model, route, PreviewBlockAdmissionStatus.DISPONIVEL, true,
                motivo, cost, source, sessionMeasured, note,
            )
        } else {
            PreviewBlockAdmission(
                model, route, PreviewBlockAdmissionStatus.INDISPONIVEL, false,
                "indisponível: bloco de 20 s custa $costText s nesta rota", cost, source,
                sessionMeasured, note,
            )
        }
    }

    /** Decisão a partir da seleção da tela (rótulo do modelo, ORT ligado, hardware). */
    fun decideForSelection(
        modelLabel: String?,
        ortEnabled: Boolean,
        hardwareLabel: String?,
    ): PreviewBlockAdmission = decide(
        PreviewBlockModel.fromLabel(modelLabel),
        PreviewBlockRoute.fromSelection(ortEnabled, hardwareLabel),
    )

    /** Conveniência booleana (o motivo continua sendo [decide]). */
    fun isAvailable(model: PreviewBlockModel?, route: PreviewBlockRoute?): Boolean =
        decide(model, route).available

    /** Matriz completa dos 16 pares (para Configurações/relatório). */
    fun allDecisions(): List<PreviewBlockAdmission> =
        measurements.map { decide(it.model, it.route) }
}
