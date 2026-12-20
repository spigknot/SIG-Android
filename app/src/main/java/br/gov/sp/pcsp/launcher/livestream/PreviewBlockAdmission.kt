package br.gov.sp.pcsp.launcher.livestream

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * ASW7A2 §2.2 — **admissão de rota** do modo "ao vivo como prévia".
 *
 * Função PURA, reutilizável pela tela de Configurações: `(modelo, rota, custo
 * medido) → disponível ou indisponível com motivo e fonte`. Não elege padrão
 * nem troca rota silenciosamente; quem chama decide pelo modelo e pela rota
 * que o usuário escolheu.
 *
 * Critério pré-registrado (`PREREGISTRO-ASW7A2.md` §3): um bloco C20-X0 de
 * 20 s só é admitido na rota se houver custo MÁXIMO MEDIDO para (modelo, rota)
 * e ele couber com folga na fala:
 * - `custo(20 s) ≤ 0,5 × 20 s = 10 s`; e
 * - `custo(20 s) ≤ 2,5 s` (para que o Parar caiba no orçamento de 2,5 s).
 *
 * Custo não medido = `NAO_MEDIDO`, indisponível com motivo "custo não medido
 * nesta rota". Medidos hoje (fontes declaradas):
 * - `v3Turbo × ORT NPU` = 1,553 s (ASW6B5 §5 — 36 blocos C20-X0 `arquivo`,
 *   ORT NPU W8A16; máximo 1,553 s, mediana 0,672 s) → disponível;
 * - `v3Turbo × whisper.cpp` = 68,31 s (ASW6B5 §2.5 — whisper.cpp Turbo F16
 *   CPU, r8fa/N1-A: 183,481 s de parede em 53,720 s de áudio) → indisponível.
 * Os outros 14 pares (Tiny/Base/Small em todas as rotas e Turbo em ORT
 * CPU/ORTHYBRID) ficam `NAO_MEDIDO`.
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

    private val symbols = DecimalFormatSymbols(Locale.forLanguageTag("pt-BR"))
    private val fmt = DecimalFormat("0.###", symbols)

    /** Custo máximo medido por (modelo, rota); lista completa dos 16 pares. */
    val measurements: List<PreviewBlockCostMeasurement> = buildList {
        for (m in PreviewBlockModel.entries) {
            for (r in PreviewBlockRoute.entries) {
                val (cost, source) = when {
                    m == PreviewBlockModel.LARGE_V3_TURBO && r == PreviewBlockRoute.ORT_NPU ->
                        1.553 to "ASW6B5 §5 — coleta C20-X0 arquivo (36 blocos, LARGE V3 TURBO, ORT NPU W8A16): máximo 1,553 s (mediana 0,672 s)"
                    m == PreviewBlockModel.LARGE_V3_TURBO && r == PreviewBlockRoute.WHISPER_CPP ->
                        68.31 to "ASW6B5 §2.5 — whisper.cpp Turbo F16 CPU (r8fa, N1-A: 183,481 s de parede / 53,720 s de áudio = 3,415× ⇒ 68,31 s por 20 s)"
                    else -> null to null
                }
                add(PreviewBlockCostMeasurement(m, r, cost, source))
            }
        }
    }

    fun measurementFor(model: PreviewBlockModel, route: PreviewBlockRoute): PreviewBlockCostMeasurement? =
        measurements.firstOrNull { it.model == model && it.route == route }

    /**
     * Decisão pura para (modelo, rota). Sem custo medido ou fora do critério,
     * `available=false` com o motivo exigido; nunca infere custo nem padrão.
     */
    fun decide(model: PreviewBlockModel?, route: PreviewBlockRoute?): PreviewBlockAdmission {
        if (model == null || route == null) return decideWithCost(model, route, null, null)
        val measurement = measurementFor(model, route)
        return decideWithCost(model, route, measurement?.cost20sMaxS, measurement?.source)
    }

    /**
     * Núcleo puro do critério com custo/fonte injetados — usado pelos testes
     * de limite (`custo ≤ 2,5 s` e `custo ≤ 0,5 × 20 s`) e pela decisão real.
     */
    internal fun decideWithCost(
        model: PreviewBlockModel?,
        route: PreviewBlockRoute?,
        cost20sMaxS: Double?,
        source: String?,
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
        val ok = cost <= MAX_COST_S && cost <= limitByDuration
        return if (ok) {
            PreviewBlockAdmission(
                model, route, PreviewBlockAdmissionStatus.DISPONIVEL, true,
                "bloco de 20 s custa $costText s nesta rota", cost, source,
            )
        } else {
            PreviewBlockAdmission(
                model, route, PreviewBlockAdmissionStatus.INDISPONIVEL, false,
                "indisponível: bloco de 20 s custa $costText s nesta rota", cost, source,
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
