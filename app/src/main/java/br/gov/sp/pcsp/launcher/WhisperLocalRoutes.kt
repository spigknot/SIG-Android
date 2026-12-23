package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute

/**
 * INT-1 §3.3 — **regra pura** das quatro rotas de um modelo do Whisper local.
 *
 * Para cada modelo (Tiny, Base, Small, Large V3 Turbo) devolve as quatro rotas
 * na ordem da matriz (`whisper.cpp`, ORT CPU, ORT NPU, ORT HYBRID), cada uma
 * com estado e motivo:
 * - **PRONTA**: todos os pacotes necessários estão presentes e o aparelho é
 *   compatível;
 * - **NAO_INSTALADA**: falta pacote ou algum pacote está corrompido (o motivo
 *   lista o que falta);
 * - **INCOMPATIVEL**: a rota não existe para o modelo (HYBRID só no Large V3
 *   Turbo) ou o aparelho não atende (ABI sem nativos, NPU fora de Qualcomm/SM8550).
 *
 * Nenhuma rota é eleita padrão. `choose` implementa a escolha: uma única rota
 * pronta é usada e a tela mostra qual; mais de uma sem escolha pede escolha sem
 * sugerir; rota gravada que deixou de estar pronta fica indisponível com o
 * motivo e **não** troca por outra. Rota fora/`NAO_MEDIDO` na admissão de
 * prévia não muda a rota (quem decide é a admissão da INT-1 §3.4).
 *
 * Pacotes por rota (confirmados no código):
 * - `whisper.cpp`: ggml do modelo + componentes nativos do SIG (contém
 *   `libsig_whisper.so`, ffmpeg e Silero no ZIP v15) + Silero (porta de fala do
 *   Streaming emulado);
 * - ORT CPU: pacote ORT do modelo + nativos (contém
 *   `libonnxruntime.so`/JNI) + Silero;
 * - ORT NPU: pacote ORT do modelo (vocab/config também usados pela NPU) +
 *   pacote NPU do modelo + QAIRT + nativos + Silero;
 * - ORT HYBRID: os mesmos do ORT NPU; só existe no Large V3 Turbo.
 *
 * O `active` do pacote ORT **nunca** é lido/alterado aqui (a consulta rápida é
 * de [WhisperOrtPackageInstaller.estadoRapido], que não publica nem recupera o
 * ponteiro). Sem Android, sem I/O e sem relógio.
 */
enum class WhisperRouteStatus { PRONTA, NAO_INSTALADA, INCOMPATIVEL }

/** Estado observado de um pacote numa conferência rápida. */
enum class WhisperPackageState { PRESENTE, AUSENTE, CORROMPIDO }

/** Pacote necessário a uma rota do Whisper local. */
enum class WhisperPackageKind(val id: String) {
    /** ZIP nativo v15 do SIG (libsig_whisper, ORT, ffmpeg, Silero entre outros). */
    NATIVE("native"),
    /** Modelo Silero VAD (porta de fala do "Streaming emulado"). */
    SILERO("silero"),
    /** Modelo ggml do modelo para o whisper.cpp. */
    GGML("ggml"),
    /** Pacote ORT do modelo (encoder/decoder/vocab/config); a NPU também o usa. */
    ORT_MODEL("ort-model"),
    /** Pacote NPU do modelo (v3 do Turbo; float/W8A16 dos menores). */
    NPU_MODEL("npu-model"),
    /** Bibliotecas QNN/HTP do QAIRT. */
    QAIRT("qairt"),
}

/** Um pacote exigido por (modelo, rota), com rótulo para a tela/relatório. */
data class WhisperPackageRequirement(
    val kind: WhisperPackageKind,
    val model: WhisperLocalModel?,
    val id: String,
    val label: String,
    val shared: Boolean,
)

/**
 * Fatos observados pelo chamador (Android) para a decisão pura.
 *
 * `packageStates` é indexado por [WhisperPackageRequirement.id]; pacote sem
 * entrada conta como `AUSENTE` (nunca "presente por omissão").
 */
data class WhisperRouteFacts(
    val abi: String,
    val sdkInt: Int,
    val socModel: String?,
    val socManufacturer: String?,
    val packageStates: Map<String, WhisperPackageState> = emptyMap(),
)

/** Decisão de uma rota para um modelo, com motivo e o que falta. */
data class WhisperRouteDecision(
    val model: WhisperLocalModel,
    val route: PreviewBlockRoute,
    val status: WhisperRouteStatus,
    val reason: String,
    val missingPackages: List<String> = emptyList(),
    val corruptPackages: List<String> = emptyList(),
    val packages: List<WhisperPackageRequirement> = emptyList(),
)

/** Resultado da escolha de rota (sem eleição e sem troca silenciosa). */
enum class WhisperRouteChoiceStatus { USAR, PEDIR_ESCOLHA, INDISPONIVEL }

/** Escolha entre as rotas de um modelo; `route` só é preenchida quando há uma rota efetiva. */
data class WhisperRouteChoice(
    val model: WhisperLocalModel,
    val status: WhisperRouteChoiceStatus,
    val route: PreviewBlockRoute?,
    val displayName: String?,
    val reason: String,
)

/** Implementação pura da regra de rotas e pacotes do Whisper local. */
object WhisperLocalRoutes {

    /** ABIs com componentes nativos publicados (mesmas chaves de [NativeDependencyManager]). */
    val ABI_NATIVAS: Set<String> = setOf("arm64-v8a", "x86_64")

    /** As quatro rotas na ordem da matriz. */
    val routes: List<PreviewBlockRoute> = PreviewBlockRoute.entries

    /** Nome exibido na tela para cada rota (§3.3). */
    fun screenName(route: PreviewBlockRoute): String = when (route) {
        PreviewBlockRoute.WHISPER_CPP -> "CPU (whisper.cpp)"
        PreviewBlockRoute.ORT_CPU -> "CPU (Onnx RT)"
        PreviewBlockRoute.ORT_NPU -> "NPU (Onnx RT)"
        PreviewBlockRoute.ORT_HYBRID -> "NPU + CPU (Onnx RT)"
    }

    /** `true` quando a rota é oferecida para o modelo (HYBRID só no Turbo). */
    fun routeOffered(model: WhisperLocalModel, route: PreviewBlockRoute): Boolean =
        route != PreviewBlockRoute.ORT_HYBRID || model == WhisperLocalModel.V3TURBO

    /** Pacotes necessários ao par (modelo, rota); HYBRID reusa os do ORT NPU. */
    fun packagesFor(
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
    ): List<WhisperPackageRequirement> {
        val native = WhisperPackageRequirement(
            WhisperPackageKind.NATIVE, null, WhisperPackageKind.NATIVE.id,
            "Componentes nativos do SIG (libsig_whisper, ORT, ffmpeg)", shared = true,
        )
        val silero = WhisperPackageRequirement(
            WhisperPackageKind.SILERO, null, WhisperPackageKind.SILERO.id,
            "Silero VAD (porta de fala do Streaming emulado)", shared = true,
        )
        val ggml = WhisperPackageRequirement(
            WhisperPackageKind.GGML, model, "${WhisperPackageKind.GGML.id}:${model.key}",
            "Modelo ggml ${model.displayName} (${model.ggmlFileName})", shared = false,
        )
        val ort = WhisperPackageRequirement(
            WhisperPackageKind.ORT_MODEL, model,
            "${WhisperPackageKind.ORT_MODEL.id}:${model.ortModel}",
            "Pacote ORT ${model.displayName} (encoder, decoder, vocab, config)",
            shared = true,
        )
        val npuLabel = when (model) {
            WhisperLocalModel.TINY, WhisperLocalModel.BASE -> "Pacote NPU ${model.displayName} (float FP16)"
            WhisperLocalModel.SMALL -> "Pacote NPU ${model.displayName} (W8A16)"
            WhisperLocalModel.V3TURBO -> "Pacote NPU ${model.displayName} (v3, W8A16)"
        }
        val npu = WhisperPackageRequirement(
            WhisperPackageKind.NPU_MODEL, model,
            "${WhisperPackageKind.NPU_MODEL.id}:${model.ortModel}",
            npuLabel, shared = true,
        )
        val qairt = WhisperPackageRequirement(
            WhisperPackageKind.QAIRT, null, WhisperPackageKind.QAIRT.id,
            "QAIRT (bibliotecas QNN/HTP)", shared = true,
        )
        return when (route) {
            PreviewBlockRoute.WHISPER_CPP -> listOf(ggml, native, silero)
            PreviewBlockRoute.ORT_CPU -> listOf(ort, native, silero)
            PreviewBlockRoute.ORT_NPU, PreviewBlockRoute.ORT_HYBRID ->
                listOf(ort, npu, qairt, native, silero)
        }
    }

    /** Motivo de incompatibilidade do par com o aparelho/modelo; `null` = compatível. */
    private fun incompatibleReason(
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        facts: WhisperRouteFacts,
    ): String? {
        if (!routeOffered(model, route)) {
            return "rota ${screenName(route)} não existe para ${model.displayName} " +
                "(só para o Large V3 Turbo)"
        }
        if (facts.abi !in ABI_NATIVAS) {
            return "ABI ${facts.abi.ifBlank { "desconhecida" }} sem componentes nativos do Whisper"
        }
        if (route == PreviewBlockRoute.ORT_NPU || route == PreviewBlockRoute.ORT_HYBRID) {
            if (facts.sdkInt < 31) {
                return "NPU HTP exige Android 12 ou mais recente (API 31)"
            }
            if (!WhisperOrtHtpAdmissao.fabricanteAdmitido(facts.socManufacturer)) {
                return "NPU HTP exige aparelho Qualcomm (fabricante " +
                    "${facts.socManufacturer?.ifBlank { null } ?: "desconhecido"})"
            }
            val soc = WhisperOrtHtpAdmissao.socDe(facts.socModel)
                ?: return "SoC ${WhisperOrtHtpAdmissao.normalizarSoc(facts.socModel).ifEmpty { "desconhecido" }} " +
                    "não reconhecido"
            if (!soc.habilitado) {
                return "SoC ${soc.modelo} está desligado nesta versão"
            }
        }
        return null
    }

    /** Decide uma rota do [model] a partir dos fatos observados. */
    fun decide(
        model: WhisperLocalModel,
        route: PreviewBlockRoute,
        facts: WhisperRouteFacts,
    ): WhisperRouteDecision {
        val packages = packagesFor(model, route)
        incompatibleReason(model, route, facts)?.let { motivo ->
            return WhisperRouteDecision(
                model, route, WhisperRouteStatus.INCOMPATIVEL,
                "incompatível: $motivo", packages = packages,
            )
        }
        val missing = mutableListOf<String>()
        val corrupt = mutableListOf<String>()
        for (requirement in packages) {
            when (facts.packageStates[requirement.id] ?: WhisperPackageState.AUSENTE) {
                WhisperPackageState.PRESENTE -> Unit
                WhisperPackageState.AUSENTE -> missing += requirement.label
                WhisperPackageState.CORROMPIDO -> corrupt += requirement.label
            }
        }
        if (missing.isEmpty() && corrupt.isEmpty()) {
            return WhisperRouteDecision(
                model, route, WhisperRouteStatus.PRONTA, "pronta", packages = packages,
            )
        }
        val detalhes = buildList {
            if (missing.isNotEmpty()) add("falta " + missing.joinToString(", "))
            if (corrupt.isNotEmpty()) add("pacote corrompido: " + corrupt.joinToString(", "))
        }.joinToString("; ")
        return WhisperRouteDecision(
            model, route, WhisperRouteStatus.NAO_INSTALADA,
            "não instalada: $detalhes",
            missingPackages = missing, corruptPackages = corrupt, packages = packages,
        )
    }

    /** As quatro rotas do [model] com estado e motivo, na ordem da matriz. */
    fun decideAll(model: WhisperLocalModel, facts: WhisperRouteFacts): List<WhisperRouteDecision> =
        routes.map { decide(model, it, facts) }

    /**
     * Escolha da rota efetiva para o [model].
     *
     * @param storedRouteId rota gravada (`stt.whisper.<modelo>.route`), ou `null`
     *   se nenhuma escolha foi feita. Um valor desconhecido também é "gravado":
     *   fica indisponível, sem troca.
     */
    fun choose(
        model: WhisperLocalModel,
        decisions: List<WhisperRouteDecision>,
        storedRouteId: String?,
    ): WhisperRouteChoice {
        val stored = storedRouteId?.takeIf { it.isNotBlank() }
        if (stored != null) {
            val route = PreviewBlockRoute.entries.firstOrNull { it.id == stored }
                ?: return WhisperRouteChoice(
                    model, WhisperRouteChoiceStatus.INDISPONIVEL, null, null,
                    "rota gravada não reconhecida: $stored",
                )
            val decision = decisions.firstOrNull { it.route == route }
                ?: return WhisperRouteChoice(
                    model, WhisperRouteChoiceStatus.INDISPONIVEL, route, screenName(route),
                    "rota gravada indisponível: decisão ausente para ${screenName(route)}",
                )
            if (decision.status == WhisperRouteStatus.PRONTA) {
                return WhisperRouteChoice(
                    model, WhisperRouteChoiceStatus.USAR, route, screenName(route),
                    "rota gravada pronta: ${screenName(route)}",
                )
            }
            return WhisperRouteChoice(
                model, WhisperRouteChoiceStatus.INDISPONIVEL, route, screenName(route),
                "rota gravada indisponível: ${decision.reason}",
            )
        }
        val ready = decisions.filter { it.status == WhisperRouteStatus.PRONTA }
        return when {
            ready.size == 1 -> {
                val only = ready.single().route
                WhisperRouteChoice(
                    model, WhisperRouteChoiceStatus.USAR, only, screenName(only),
                    "única rota pronta: ${screenName(only)}",
                )
            }
            ready.size > 1 -> WhisperRouteChoice(
                model, WhisperRouteChoiceStatus.PEDIR_ESCOLHA, null, null,
                "mais de uma rota pronta (" +
                    ready.joinToString(", ") { screenName(it.route) } +
                    "); escolha explícita necessária",
            )
            else -> WhisperRouteChoice(
                model, WhisperRouteChoiceStatus.INDISPONIVEL, null, null,
                "nenhuma rota pronta para ${model.title}",
            )
        }
    }
}
