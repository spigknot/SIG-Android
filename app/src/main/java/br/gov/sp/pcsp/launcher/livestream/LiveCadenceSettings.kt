package br.gov.sp.pcsp.launcher.livestream

/**
 * ASW4 — preferência do perfil de cadência (ESPEC §4, decisão de Gustavo 16/12/2026).
 *
 * Chaves de SharedPreferences:
 * - perfil escolhido (string do wire: FAST/BALANCED/LONG);
 * - chave de laboratório do caminho novo ([LiveStreamingLab.PREF_KEY]).
 *
 * O padrão de fábrica lido daqui é decidido por Gustavo: `Equilibrado`
 * (provisório até a prova no aparelho). Valor desconhecido nunca vira sucesso
 * silencioso: cai no padrão e o chamador pode registrar o motivo.
 */
object LiveCadenceSettings {

    const val PREF_PROFILE: String = "live_cadence_profile"

    val defaultProfile: LiveCadenceProfile = LiveCadenceProfile.DEFAULT

    /** Interpreta o valor persistido; ausente/desconhecido = padrão. */
    fun fromStored(stored: String?): LiveCadenceProfile = LiveCadenceProfile.fromWire(stored) ?: defaultProfile

    /** Grava no formato estável do wire. */
    fun toStored(profile: LiveCadenceProfile): String = profile.wire

    /** Opções para a UI: nome, ajuda, disponibilidade e motivo (nunca esconde um perfil). */
    fun optionsFor(route: LiveRouteCost): List<LiveProfileOption> = LiveStreamingGovernor.options(route)

    /** Perfil pedido ajustado à rota/térmica com motivo (para o recibo da sessão). */
    fun decide(
        requested: LiveCadenceProfile,
        route: LiveRouteCost,
        thermal: LiveThermalReading = LiveThermalReading.unavailable(),
    ): LiveCadenceDecision = LiveStreamingGovernor.decide(requested, route, thermal)
}
