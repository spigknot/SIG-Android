package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute

/**
 * INT-3 §3.1/§3.4 — regra PURA dos seletores de modelos do Whisper.
 *
 * - um modelo aparece nos DOIS seletores (branco/arquivos e vermelho) quando
 *   tem pelo menos uma rota pronta no aparelho e o produto está habilitado;
 * - uma única rota pronta é usada e a tela diz qual;
 * - mais de uma rota pronta sem escolha → pede escolha, sem sugerir rota;
 * - rota/modelo gravado que deixou de existir fica indisponível com o motivo,
 *   nunca é trocado por outro em silêncio;
 * - a escolha de rota é por modelo e vale para os dois seletores;
 * - falha de NPU pode ser refeita na CPU só depois de confirmação; com duas
 *   rotas de CPU prontas o usuário escolhe qual.
 */
internal object WhisperSelectorPolicy {
    enum class SelectorKind { OFFLINE, STREAM }

    data class RouteOption(val route: PreviewBlockRoute, val label: String)

    sealed class RouteChoice {
        data class Ready(
            val route: PreviewBlockRoute,
            val label: String,
            val reason: String,
        ) : RouteChoice()

        data class Choose(
            val model: WhisperLocalModel,
            val options: List<RouteOption>,
            val reason: String,
        ) : RouteChoice()

        data class Unavailable(
            val model: WhisperLocalModel,
            val reason: String,
        ) : RouteChoice()
    }

    data class SelectionState(
        val selectedId: String,
        val route: PreviewBlockRoute? = null,
        val routeLabel: String = "",
        val unavailable: String = "",
    )

    sealed class SelectionAction {
        data class Applied(val state: SelectionState) : SelectionAction()
        data class AskRoute(
            val pending: SelectionState,
            val options: List<RouteOption>,
            val reason: String,
        ) : SelectionAction()

        data class Unavailable(val state: SelectionState, val reason: String) : SelectionAction()
    }

    sealed class CpuRetry {
        data object None : CpuRetry()
        data class Confirm(val option: RouteOption) : CpuRetry()
        data class Choose(val options: List<RouteOption>) : CpuRetry()
    }

    private fun optionsOf(decisions: List<WhisperRouteDecision>): List<RouteOption> =
        decisions.filter { it.status == WhisperRouteStatus.PRONTA }.map {
            RouteOption(it.route, WhisperLocalRoutes.screenName(it.route))
        }

    /** Modelos do catálogo com ao menos uma rota pronta (ordem fixa do catálogo). */
    fun readyModels(facts: WhisperRouteFacts, enabled: Boolean): List<WhisperLocalModel> {
        if (!enabled) return emptyList()
        return WhisperLocalModel.entries.filter { model ->
            WhisperLocalRoutes.decideAll(model, facts).any { it.status == WhisperRouteStatus.PRONTA }
        }
    }

    /** IDs de um seletor: só os modelos com ao menos uma rota pronta. */
    fun selectorIds(
        kind: SelectorKind,
        facts: WhisperRouteFacts,
        enabled: Boolean,
    ): List<String> = readyModels(facts, enabled).map { model ->
        if (kind == SelectorKind.OFFLINE) model.offlineId else model.streamId
    }

    /** IDs para o inventário rápido (offline + vermelho) dos modelos prontos. */
    fun quickInstalledIds(facts: WhisperRouteFacts, enabled: Boolean): Set<String> {
        val ids = LinkedHashSet<String>()
        for (model in readyModels(facts, enabled)) {
            ids += model.offlineId
            ids += model.streamId
        }
        return ids
    }

    fun choice(model: WhisperLocalModel, facts: WhisperRouteFacts, storedRouteId: String?): RouteChoice {
        val decisions = WhisperLocalRoutes.decideAll(model, facts)
        return when (val chosen = WhisperLocalRoutes.choose(model, decisions, storedRouteId)) {
            else -> when (chosen.status) {
                WhisperRouteChoiceStatus.USAR -> {
                    val route = chosen.route
                    if (route == null) {
                        RouteChoice.Unavailable(model, chosen.reason.ifBlank { "rota pronta ausente" })
                    } else {
                        RouteChoice.Ready(route, chosen.displayName ?: WhisperLocalRoutes.screenName(route), chosen.reason)
                    }
                }
                WhisperRouteChoiceStatus.PEDIR_ESCOLHA ->
                    RouteChoice.Choose(model, optionsOf(decisions), chosen.reason)
                WhisperRouteChoiceStatus.INDISPONIVEL ->
                    RouteChoice.Unavailable(model, chosen.reason)
            }
        }
    }

    /**
     * Seleção do usuário no spinner. Devolve a ação de UI: aplicada, pedir
     * escolha de rota (sem sugestão) ou indisponível (motivo). Cancelar a
     * escolha devolve o estado anterior (`previous`), sem gravar nada.
     */
    fun select(
        selectedId: String,
        facts: WhisperRouteFacts,
        storedRouteId: String?,
        enabled: Boolean,
    ): SelectionAction {
        if (!enabled) {
            return SelectionAction.Unavailable(
                SelectionState(selectedId, unavailable = "Whisper local desligado nesta versão"),
                "Whisper local desligado nesta versão",
            )
        }
        val model = WhisperCatalogLookup.model(selectedId)
            ?: return SelectionAction.Unavailable(
                SelectionState(selectedId, unavailable = "modelo Whisper local desconhecido: $selectedId"),
                "modelo Whisper local desconhecido: $selectedId",
            )
        return when (val c = choice(model, facts, storedRouteId)) {
            is RouteChoice.Ready -> SelectionAction.Applied(
                SelectionState(selectedId, c.route, c.label),
            )
            is RouteChoice.Choose -> SelectionAction.AskRoute(
                SelectionState(selectedId), c.options, c.reason,
            )
            is RouteChoice.Unavailable -> SelectionAction.Unavailable(
                SelectionState(selectedId, unavailable = c.reason), c.reason,
            )
        }
    }

    /** Cancelar o diálogo de rota mantém a seleção anterior, sem gravar rota. */
    fun cancelRoute(previous: SelectionState): SelectionState = previous

    /** Confirmação de uma rota escolhida no diálogo (só rota pronta). */
    fun confirmRoute(
        pending: SelectionState,
        option: RouteOption,
        facts: WhisperRouteFacts,
        storedRouteId: String?,
    ): SelectionState {
        val model = WhisperCatalogLookup.model(pending.selectedId)
            ?: return SelectionState(pending.selectedId, unavailable = "modelo Whisper local desconhecido")
        val choice = choice(model, facts, storedRouteId)
        return when (choice) {
            is RouteChoice.Ready -> SelectionState(pending.selectedId, option.route, option.label)
            is RouteChoice.Choose -> {
                val allowed = choice.options.any { it.route == option.route }
                if (allowed) SelectionState(pending.selectedId, option.route, option.label)
                else SelectionState(pending.selectedId, unavailable = "rota não pronta: ${option.label}")
            }
            is RouteChoice.Unavailable -> SelectionState(pending.selectedId, unavailable = choice.reason)
        }
    }

    /**
     * Problema de uma seleção GRAVADA: `null` quando não é Whisper ou quando a
     * seleção está usável; string com o motivo quando modelo/rota sumiu. Nunca
     * devolve outra rota para substituir.
     */
    fun storedProblem(
        selectedId: String,
        facts: WhisperRouteFacts,
        storedRouteId: String?,
        enabled: Boolean,
    ): String? {
        if (!enabled) return null
        if (!LocalAsrCatalog.isWhisper(selectedId) && !selectedId.startsWith("local.whisper")) return null
        val model = WhisperCatalogLookup.model(selectedId)
            ?: return "modelo Whisper local desconhecido: $selectedId"
        return when (val c = choice(model, facts, storedRouteId)) {
            is RouteChoice.Ready -> null
            is RouteChoice.Choose -> "rota não escolhida: ${c.reason}"
            is RouteChoice.Unavailable -> c.reason
        }
    }

    /** Rótulo de rota da seleção para a tela; vazio quando não há rota usável. */
    fun routeLabel(
        selectedId: String,
        facts: WhisperRouteFacts,
        storedRouteId: String?,
        enabled: Boolean,
    ): String {
        if (!enabled || !LocalAsrCatalog.isWhisper(selectedId)) return ""
        val model = WhisperCatalogLookup.model(selectedId) ?: return ""
        return when (val c = choice(model, facts, storedRouteId)) {
            is RouteChoice.Ready -> c.label
            else -> ""
        }
    }

    /** Rota efetiva (pronta) de um modelo, ou `null` quando precisa escolher/indisponível. */
    fun effectiveRoute(
        model: WhisperLocalModel,
        facts: WhisperRouteFacts,
        storedRouteId: String?,
    ): PreviewBlockRoute? = (choice(model, facts, storedRouteId) as? RouteChoice.Ready)?.route

    /** Opções de rota PRONTAS do modelo (sem sugerir preferência). */
    fun readyOptions(model: WhisperLocalModel, facts: WhisperRouteFacts): List<RouteOption> =
        optionsOf(WhisperLocalRoutes.decideAll(model, facts))

    /** Falha da NPU → refazer na CPU só com confirmação (nenhuma/uma/duas rotas). */
    fun cpuRetry(model: WhisperLocalModel, facts: WhisperRouteFacts): CpuRetry {
        val ready = WhisperLocalRoutes.decideAll(model, facts)
            .filter {
                it.status == WhisperRouteStatus.PRONTA &&
                    (it.route == PreviewBlockRoute.WHISPER_CPP || it.route == PreviewBlockRoute.ORT_CPU)
            }.map { RouteOption(it.route, WhisperLocalRoutes.screenName(it.route)) }
        return when (ready.size) {
            0 -> CpuRetry.None
            1 -> CpuRetry.Confirm(ready.single())
            else -> CpuRetry.Choose(ready)
        }
    }

    /** `true` quando o seletor do microfone vermelho está num modelo Whisper habilitado. */
    fun isWhisperSelection(selectedId: String?, enabled: Boolean): Boolean =
        enabled && selectedId != null && LocalAsrCatalog.isWhisper(selectedId)
}

/** Lookup isolado do catálogo (mesmo do app), separado para teste puro. */
internal object WhisperCatalogLookup {
    fun model(id: String?): WhisperLocalModel? = WhisperLocalCatalog.modelFor(id)
}

/** INT-3 §3.2 — idiomas aceitos pelo Whisper local nas quatro rotas. */
object WhisperLanguages {
    val CODES: List<String> = listOf("pt", "en", "es")

    fun normalize(code: String?): String? =
        code?.trim()?.lowercase()?.takeIf { it in CODES }

    fun supported(code: String?): Boolean = normalize(code) != null

    fun label(code: String): String = when (normalize(code)) {
        "pt" -> "português"
        "en" -> "inglês"
        "es" -> "espanhol"
        else -> code
    }
}

