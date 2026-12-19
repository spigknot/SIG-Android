package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW4 — `LiveStreamingGovernor`: cadência e proteção térmica como seam puro.
 *
 * Duas responsabilidades, ambas sem Android, sem I/O e sem relógio de parede:
 *
 * 1. **Perfis de cadência** (decisão de Gustavo, 16/12/2026): nomes de produto,
 *    nunca segundos crus na UI. Os passos são os da linha PC (ASW3E):
 *    `FAST` = 1.250 ms (G1), `BALANCED` = 1.750 ms (G2), `LONG` = 2.500 ms (G3).
 *    Perfil que a rota não comporta fica **indisponível com motivo**, nunca é
 *    trocado em silêncio (ESPEC §4.2).
 * 2. **Proteção térmica acima da escolha do usuário** (ESPEC §4.4, I15): perto
 *    do limite de pele do PJA110 (46,5 °C) ou com status térmico severo, a
 *    cadência é reduzida (ou avisada) qualquer que seja o perfil, e o motivo
 *    entra no recibo.
 *
 * O modelo térmico da linha PC é **indicativo** (ESPEC §6); aqui ele só decide
 * *quando avisar e quando desacelerar*, nunca promete duração.
 */

/** Perfil de cadência exibido ao usuário. */
enum class LiveCadenceProfile(
    val wire: String,
    val title: String,
    val help: String,
    val stepMs: Long,
) {
    /** G1: acompanha melhor a fala; aquece antes. */
    FAST(
        wire = "FAST",
        title = "Rápido — sessões curtas",
        help = "Acompanha melhor a fala, mas aquece antes.",
        stepMs = 1_250L,
    ),

    /** G2: padrão de fábrica provisório; ~5 min. */
    BALANCED(
        wire = "BALANCED",
        title = "Equilibrado — ~5 min",
        help = "Dura cerca de 5 min com o governador G0→G2. Padrão de fábrica.",
        stepMs = 1_750L,
    ),

    /** G3: dura mais e erra mais (pior consistente da ASW3E). */
    LONG(
        wire = "LONG",
        title = "Longo — até ~10 min, menos preciso",
        help = "Dura mais, mas erra mais; os tempos variam com o ambiente.",
        stepMs = 2_500L,
    ),
    ;

    /**
     * Cadência base adaptativa (G0) quando o perfil está livre de proteção:
     * só o **Equilibrado** — é o "governador G0→G2" da ESPEC §4.1: começa no
     * autopaced do governador e a proteção térmica o leva a G2 (1,75 s).
     * `Rápido` é G1 fixo e `Longo` é G3 fixo.
     */
    val adaptiveBase: Boolean get() = this == BALANCED

    /** Perfil seguinte mais lento (null no mais longo). */
    fun slower(): LiveCadenceProfile? = when (this) {
        FAST -> BALANCED
        BALANCED -> LONG
        LONG -> null
    }

    companion object {
        /** Perfil padrão de fábrica: decisão de Gustavo (16/12/2026), provisória até a prova no aparelho. */
        val DEFAULT: LiveCadenceProfile = BALANCED

        fun fromWire(value: String?): LiveCadenceProfile? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
    }
}

/** Limite de pele do PJA110 usado pelo governador térmico (ASW3D/ASW3E). */
const val LIVE_SKIN_LIMIT_C: Double = 46.5

/** Pele acima disto gera aviso, sem trocar a cadência ainda (pré-registro ASW3E). */
const val LIVE_SKIN_WARN_C: Double = 45.0

/** Status térmico Android a partir do qual a proteção reduz a cadência. */
const val LIVE_THERMAL_STATUS_SEVERE: Int = 3

/**
 * ASW5B §2.5 — limiar de **troca** de cadência por `getThermalHeadroom`.
 *
 * Medido no PJA110 na ASW5: o headroom cruzou 0,85 entre 92 e 128 s ANTES do
 * `thermalStatus 3`, com pele de 42,3–44,4 °C, e **nunca chegou a 1,0** (máximo
 * 0,98/0,9505/0,9619 nas três sessões). Com o limiar em 1,0 — a semântica do
 * Android — a proteção de cadência nunca disparava neste aparelho: as três
 * sessões terminaram em `ERROR`/`PARTIAL` no estrangulamento.
 *
 * Calibração declarada: um aparelho (PJA110), um dia (16/12/2026). Trocar o
 * valor exige nova medição, não opinião.
 */
const val LIVE_THERMAL_HEADROOM_SWAP: Double = 0.85

/**
 * ASW5B §2.5 — limiar de **aviso** por headroom, ANTES da troca.
 *
 * Avisa em 0,80 e troca em 0,85: o operador vê o perigo térmico chegar antes de
 * a cadência mudar. Os dois valores são declarados no recibo (`adjusted_by =
 * "thermal_aviso"` / `"thermal_limite"`).
 */
const val LIVE_THERMAL_HEADROOM_WARN: Double = 0.80

/**
 * ASW6A §5.2 — escalonamento do Rápido: em `atLimit` ele vai primeiro para
 * BALANCED (1,75 s). Só cai para LONG (2,5 s) se um destes sinais de piora
 * aparecer. A calibração é de um único aparelho (PJA110) e será reavaliada com
 * as curvas reais das ASW5D/G/H/I.
 */
const val LIVE_THERMAL_HEADROOM_LONG: Double = 0.92
const val LIVE_THERMAL_STATUS_LONG: Int = 2
const val LIVE_SKIN_LONG_C: Double = 45.5

/**
 * ASW5H §2 — intervalo mínimo entre leituras do `PowerManager.getThermalHeadroom`.
 *
 * ASW5G: o laço ao vivo chamava `thermal()` a cada poll de ~50 ms (a decisão era
 * tomada antes do teste de disparo). Só a passada 0 gravou headroom (0,5907);
 * as 155 seguintes gravaram `headroom = null` com status 0 — a leitura virava
 * `NaN`/indisponível sob chamadas repetidas, e o governador nunca viu 0,85
 * (0 reajustes em 98,95 s). A sonda do lab, no MESMO aparelho, lia a 1 Hz e
 * sempre obteve valor finito. Cache declarado: no máximo uma leitura a cada
 * 1,1 s (o laço de passadas é ≥ 0,9 s; a decisão usa leitura com até ~1,1 s).
 */
const val LIVE_THERMAL_READ_MIN_INTERVAL_MS: Long = 1_100L

/**
 * Limiar legado de throttling do Android (1,0 = sem folga). Mantido como
 * referência documental; a decisão do governador usa
 * [LIVE_THERMAL_HEADROOM_SWAP] (0,85) — ver ASW5B §2.5.
 */
const val LIVE_THERMAL_HEADROOM_LIMIT: Double = 1.0

/** Custo medido de uma janela na rota escolhida (ESPEC §4.2). */
data class LiveRouteCost(
    val decodeMsPerWindow: Long,
    val source: String = "medido",
    /**
     * ASW5E §2.1 — teto de janela da rota em ms (`null` = parâmetros atuais).
     * A rota HTP medida em 12 s (R1/turbo e small NPU) não pode receber janela
     * maior que a faixa em que o custo foi medido; a final é encadeada.
     */
    val maxWindowMs: Long? = null,
)

/**
 * Leitura térmica tipada, amostrada por fronteira de passada (ESPEC §3.2).
 * `skinC`/`slackS` só existem quando o aparelho fornece sem permissão nova;
 * `source` diz de onde veio (`sensor`, `headroom`, `status`, `estimador`);
 * `headroom` é o valor cru do `PowerManager.getThermalHeadroom` (1,0 = limiar).
 */
data class LiveThermalReading(
    val skinC: Double? = null,
    val thermalStatus: Int = 0,
    val slackS: Double? = null,
    val source: String = "NONE",
    val headroom: Double? = null,
) {
    /**
     * Proteção obrigatória: limite de pele, **headroom no limiar de troca
     * (0,85 — ASW5B §2.5)** ou status severo. O status severo continua sendo a
     * trava final: ele nunca é o único gatilho (no aparelho ele chega depois).
     */
    val atLimit: Boolean
        get() = (skinC != null && skinC >= LIVE_SKIN_LIMIT_C) ||
            (headroom != null && headroom >= LIVE_THERMAL_HEADROOM_SWAP) ||
            thermalStatus >= LIVE_THERMAL_STATUS_SEVERE

    /** Aviso sem trocar cadência (headroom 0,80–0,85 ou status 2). */
    val warn: Boolean
        get() = (skinC != null && skinC >= LIVE_SKIN_WARN_C && skinC < LIVE_SKIN_LIMIT_C) ||
            (headroom != null && headroom >= LIVE_THERMAL_HEADROOM_WARN &&
                headroom < LIVE_THERMAL_HEADROOM_SWAP) ||
            (thermalStatus >= 2 && thermalStatus < LIVE_THERMAL_STATUS_SEVERE)

    companion object {
        /** Leitura indisponível — jamais silenciosa: `source = NONE` viaja no recibo. */
        fun unavailable(): LiveThermalReading = LiveThermalReading(source = "NONE")
    }
}

/** Disponibilidade de um perfil na rota atual. */
data class LiveProfileOption(
    val profile: LiveCadenceProfile,
    val available: Boolean,
    val reason: String,
)

/** Decisão de cadência de uma passada, com o motivo do ajuste (recibo §4.3). */
data class LiveCadenceDecision(
    val requested: LiveCadenceProfile,
    val effective: LiveCadenceProfile,
    val stepMs: Long,
    val adjustedBy: String?,
    val reason: String,
    val thermal: LiveThermalReading,
    val route: LiveRouteCost,
    /** `true` = o passo efetivo é o autopaced G0 (medido), não `stepMs` do perfil. */
    val adaptive: Boolean = false,
) {
    /** Entrada para o recibo da sessão. */
    fun receiptLine(passIndex: Int): LiveCadenceReceiptLine =
        LiveCadenceReceiptLine(
            passIndex, effective.wire, stepMs, adjustedBy, reason,
            thermal.skinC, thermal.thermalStatus, thermal.headroom,
        )
}

/** Uma linha do recibo de cadência (por passada). */
data class LiveCadenceReceiptLine(
    val passIndex: Int,
    val profile: String,
    val stepMs: Long,
    val adjustedBy: String?,
    val reason: String,
    val skinC: Double?,
    val thermalStatus: Int,
    /** Headroom cru do `getThermalHeadroom(0)` no instante da decisão (ASW5). */
    val headroom: Double? = null,
)

/**
 * Governador puro: perfis × rota × térmica.
 *
 * Regras, nesta ordem (a proteção nunca fica abaixo da escolha do usuário):
 * 1. perfil indisponível na rota → ajusta para o próximo mais rápido **disponível**
 *    ou, se nenhum, mantém e declara (`route`);
 * 2. pele no limite/status severo → vai para o passo mais lento disponível
 *    (`thermal_limite`), mesmo que o usuário tenha escolhido `FAST`;
 * 3. aviso térmico → mantém o passo e registra `thermal_aviso`.
 */
object LiveStreamingGovernor {

    /** Custo máximo (ms por janela) que cada perfil comporta. */
    fun supported(profile: LiveCadenceProfile, route: LiveRouteCost): Boolean =
        route.decodeMsPerWindow <= profile.stepMs

    /** Perfis com disponibilidade explícita para a UI (nunca some um perfil em silêncio). */
    fun options(route: LiveRouteCost): List<LiveProfileOption> =
        LiveCadenceProfile.entries.map { profile ->
            val ok = supported(profile, route)
            LiveProfileOption(
                profile = profile,
                available = ok,
                reason = if (ok) "" else "decode de ${route.decodeMsPerWindow} ms não cabe no passo de ${profile.stepMs} ms",
            )
        }

    /** Decide a cadência efetiva da passada. */
    fun decide(
        requested: LiveCadenceProfile,
        route: LiveRouteCost,
        thermal: LiveThermalReading = LiveThermalReading.unavailable(),
        adaptiveStepMs: Long? = null,
        /** ASW6A §5.2 — reproduz o comportamento anterior (Rápido direto a LONG). */
        legacyAtLimitRule: Boolean = false,
    ): LiveCadenceDecision {
        var effective = requested
        var adjustedBy: String? = null
        var reason = "perfil"
        var adaptive = effective.adaptiveBase && adaptiveStepMs != null
        var stepMs = if (adaptive && adaptiveStepMs != null) adaptiveStepMs else effective.stepMs

        if (!supported(effective, route)) {
            val fasterFallback = LiveCadenceProfile.entries.firstOrNull { it != effective && supported(it, route) }
            if (fasterFallback != null) {
                effective = fasterFallback
                adaptive = false
                stepMs = effective.stepMs
                adjustedBy = "route"
                reason = "rota não comporta ${requested.wire}; ajustado para ${effective.wire}"
            } else {
                adjustedBy = "route"
                reason = "rota não comporta nenhum perfil (decode ${route.decodeMsPerWindow} ms)"
            }
        }

        if (thermal.atLimit) {
            // ASW6A §5.2 — o Rápido em proteção vai primeiro a BALANCED; só
            // escala a LONG com headroom/status/pele piores. Equilibrado e Longo
            // mantêm o contrato anterior; o parâmetro legado permite ao teste
            // reproduzir a regra antiga (Rápido direto a LONG).
            val fastEscalation = !legacyAtLimitRule && (
                (thermal.headroom != null && thermal.headroom >= LIVE_THERMAL_HEADROOM_LONG) ||
                    thermal.thermalStatus >= LIVE_THERMAL_STATUS_LONG ||
                    (thermal.skinC != null && thermal.skinC >= LIVE_SKIN_LONG_C)
                )
            val protected = when {
                requested == LiveCadenceProfile.BALANCED ->
                    if (supported(LiveCadenceProfile.BALANCED, route)) LiveCadenceProfile.BALANCED else null
                requested == LiveCadenceProfile.FAST && !legacyAtLimitRule && !fastEscalation ->
                    if (supported(LiveCadenceProfile.BALANCED, route)) LiveCadenceProfile.BALANCED
                    else LiveCadenceProfile.entries.lastOrNull { supported(it, route) }
                else -> LiveCadenceProfile.entries.lastOrNull { supported(it, route) }
            }
            val protectedStep = protected?.stepMs
            if (protectedStep != null && protectedStep > stepMs) {
                effective = protected
                stepMs = protectedStep
                adaptive = false
                adjustedBy = "thermal_limite"
                reason = "pele ${thermal.skinC ?: "-"} °C / status ${thermal.thermalStatus}: proteção acima do perfil"
            } else if (protectedStep != null) {
                // Já está no passo protegido ou mais lento: não acelera; registra a proteção.
                adjustedBy = "thermal_limite"
                reason = "pele ${thermal.skinC ?: "-"} °C / status ${thermal.thermalStatus}: proteção acima do perfil"
            } else {
                adjustedBy = "thermal_limite"
                reason = "proteção térmica sem rota que comporte os passos"
            }
        } else if (thermal.warn && adjustedBy == null) {
            adjustedBy = "thermal_aviso"
            reason = "pele ${thermal.skinC ?: "-"} °C / status ${thermal.thermalStatus}: aviso"
        }

        return LiveCadenceDecision(
            requested = requested,
            effective = effective,
            stepMs = stepMs,
            adjustedBy = adjustedBy,
            reason = reason,
            thermal = thermal,
            route = route,
            adaptive = adaptive,
        )
    }
}

/**
 * Recibo de cadência da sessão: perfil pedido, cadência efetiva por passada e
 * o motivo de cada ajuste (`route`/`thermal`, com o valor medido).
 */
class LiveCadenceLedger {
    private val lines = mutableListOf<LiveCadenceReceiptLine>()

    val entries: List<LiveCadenceReceiptLine> get() = lines.toList()

    fun record(passIndex: Int, decision: LiveCadenceDecision) {
        lines.add(decision.receiptLine(passIndex))
    }

    /** Cadência efetiva pedida pelo produto (a do perfil, não a de uma passada). */
    fun effectiveProfileWire(requested: LiveCadenceProfile): String = requested.wire

    /** Motivos distintos registrados, na ordem em que apareceram. */
    fun adjustReasons(): List<String> =
        lines.mapNotNull { it.adjustedBy }.distinct()

    fun clear() = lines.clear()
}
