package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute

/**
 * INT-1 §3.5 — **migração pura** das preferências antigas do Whisper
 * (`SharedPreferences("whisper")`) para o formato novo de [LocalAsrSettings].
 *
 * Chaves antigas lidas (o chamador entrega `getAll()`):
 * - `selected_model` — rótulo/nome de arquivo do modelo (`tiny`, `base`,
 *   `small`, `v3Turbo`, `ggml-tiny.bin`, ...);
 * - `ort_hardware` — `CPU`, `NPU` ou `HYBRID` (nome de
 *   `WhisperSelectors.Hardware`);
 * - motor — `whisper_engine_cpp` (true = whisper.cpp) e o legado
 *   `whisper_engine_ort` (false = whisper.cpp, true = ORT), com a mesma
 *   precedência de `WhisperSelectors.useOrt`;
 * - `live_preview_blocks_enabled` — preferência do "Streaming emulado".
 *
 * Regras (sem perder escolha e sem inventar escolha):
 * - só a combinação das chaves antigas que **existe** vira chave nova;
 * - `whisper_engine_cpp=true` migra para `whisper.cpp` mesmo sem hardware;
 * - com ORT e hardware salvo, a rota é a do hardware; sem hardware salvo não há
 *   rota explícita (o default antigo não é uma escolha do usuário e, por
 *   decisão do §2, nenhuma rota é eleita em silêncio);
 * - chaves antigas ausentes/inválidas não geram rota; a preferência do modo
 *   ausente/inválida fica `null` (default continua `true`, de
 *   [LocalAsrSettings.whisperEmulated]);
 * - chaves novas já existentes vencem (a migração nunca as sobrescreve);
 * - INT-5 §4 — `selected_model` também preenche os **dois seletores** novos
 *   (`stt.rest.id` e `stt.stream.id`) com os IDs de catálogo do modelo, mas só
 *   o que ainda não foi escolhido na tela nova;
 * - a migração é gravada **uma vez** por [WhisperPrefsMigrationRunner], na
 *   abertura do app; o arquivo antigo `whisper` não é apagado (threads e motor
 *   continuam lendo dele);
 * - o resultado é **só** o conjunto de escritas.
 *
 * Sem Android, sem I/O e sem relógio.
 */
object WhisperLegacy {
    const val PREFS_NAME: String = "whisper"
    const val KEY_SELECTED_MODEL: String = "selected_model"
    const val KEY_ORT_HARDWARE: String = "ort_hardware"
    const val KEY_ENGINE_CPP: String = "whisper_engine_cpp"
    const val KEY_ENGINE_ORT: String = "whisper_engine_ort"
    const val KEY_LIVE_PREVIEW_BLOCKS: String = "live_preview_blocks_enabled"
}

/** Resultado da migração pura: rotas por chave de modelo, modo emulado e seletores. */
data class WhisperPrefsMigration(
    /** `WhisperLocalModel.key` → `PreviewBlockRoute.id`. */
    val routes: Map<String, String>,
    /** `null` = nada a gravar (ausente/inválido); default `true` permanece. */
    val emulated: Boolean?,
    /** INT-5 §4 — ID do seletor branco (arquivos/offline) a preencher quando ausente. */
    val restId: String? = null,
    /** INT-5 §4 — ID do seletor vermelho (streaming) a preencher quando ausente. */
    val streamId: String? = null,
)

/**
 * INT-5 §4 — **plano de escritas** da migração única (`plan`): só o que falta
 * gravar, já descontadas as escolhas novas. É o que o driver da abertura do app
 * aplica em `LocalAsrSettings`; nada é escrito duas vezes.
 */
data class WhisperMigrationPlan(
    /** Rotas a gravar (modelos derivados do legado que ainda não têm rota). */
    val routes: Map<String, String>,
    /** Modo emulado a gravar (`null` = chave nova já existe ou legado inválido). */
    val emulated: Boolean?,
    /** ID do seletor branco a gravar (`null` = já escolhido). */
    val restId: String?,
    /** ID do seletor vermelho a gravar (`null` = já escolhido). */
    val streamId: String?,
) {
    /** `true` quando não há nada a gravar (segunda execução, dados inválidos). */
    val isEmpty: Boolean
        get() = routes.isEmpty() && emulated == null && restId == null && streamId == null
}

/** Implementação pura da migração descrita em [WhisperLegacy]. */
object WhisperPrefsMigrator {

    /**
     * Estado final da migração (rotas válidas existentes + rota do legado,
     * modo emulado e seletores). Não grava nada.
     *
     * @param legacy mapa bruto das chaves antigas (`SharedPreferences.getAll()`).
     * @param existingRoutes rotas novas já gravadas (`modelo` → `rota`).
     * @param existingEmulated valor novo já gravado do "Streaming emulado".
     * @param existingRouteKeys modelos cuja chave de rota **existe** (mesmo com
     *   valor inválido); nunca recebem rota vinda do legado.
     * @param existingRestId ID novo do seletor branco presente, ou `null`.
     * @param existingStreamId ID novo do seletor vermelho presente, ou `null`.
     */
    fun migrate(
        legacy: Map<String, Any?>,
        existingRoutes: Map<String, String> = emptyMap(),
        existingEmulated: Boolean? = null,
        existingRouteKeys: Set<String> = existingRoutes.keys,
        existingRestId: String? = null,
        existingStreamId: String? = null,
    ): WhisperPrefsMigration {
        val routes = LinkedHashMap<String, String>()
        for ((modelKey, route) in existingRoutes) {
            val model = WhisperLocalModel.fromKey(modelKey) ?: continue
            val parsed = LocalAsrSettings.parseWhisperRoute(route) ?: continue
            routes[model.key] = parsed.id
        }

        val model = legacyModel(legacy[WhisperLegacy.KEY_SELECTED_MODEL])
        val legacyRoute = legacyRoute(legacy)
        if (model != null && legacyRoute != null && model.key !in existingRouteKeys) {
            routes[model.key] = legacyRoute.id
        }

        val emulated = existingEmulated
            ?: (legacy[WhisperLegacy.KEY_LIVE_PREVIEW_BLOCKS] as? Boolean)

        return WhisperPrefsMigration(
            routes = routes,
            emulated = emulated,
            restId = if (model != null && existingRestId == null) model.offlineId else null,
            streamId = if (model != null && existingStreamId == null) model.streamId else null,
        )
    }

    /**
     * INT-5 §4 — só as escritas que ainda faltam. Idempotente por construção:
     * um segundo `plan` sobre o estado depois de aplicado devolve vazio.
     *
     * `existingRouteKeys`/`restId`/`streamId`/`existingEmulated` são as chaves
     * novas que **existem** (qualquer valor); o legado nunca as substitui.
     */
    fun plan(
        legacy: Map<String, Any?>,
        existingRouteKeys: Set<String> = emptySet(),
        existingEmulated: Boolean? = null,
        existingRestId: String? = null,
        existingStreamId: String? = null,
    ): WhisperMigrationPlan {
        val model = legacyModel(legacy[WhisperLegacy.KEY_SELECTED_MODEL])
        val legacyRoute = legacyRoute(legacy)
        val routes = LinkedHashMap<String, String>()
        if (model != null && legacyRoute != null && model.key !in existingRouteKeys) {
            routes[model.key] = legacyRoute.id
        }
        return WhisperMigrationPlan(
            routes = routes,
            emulated = if (existingEmulated == null) {
                legacy[WhisperLegacy.KEY_LIVE_PREVIEW_BLOCKS] as? Boolean
            } else null,
            restId = if (model != null && existingRestId == null) model.offlineId else null,
            streamId = if (model != null && existingStreamId == null) model.streamId else null,
        )
    }

    /** Rótulo ou nome de arquivo legado → modelo conhecido; desconhecido = `null`. */
    fun legacyModel(raw: Any?): WhisperLocalModel? {
        val value = (raw as? String)?.trim()?.lowercase() ?: return null
        if (value.isEmpty()) return null
        return when (value) {
            "tiny", "ggml-tiny.bin" -> WhisperLocalModel.TINY
            "base", "ggml-base.bin" -> WhisperLocalModel.BASE
            "small", "ggml-small.bin" -> WhisperLocalModel.SMALL
            "v3turbo", "large-v3-turbo", "whisper-large-v3-turbo",
            "ggml-large-v3-turbo.bin" -> WhisperLocalModel.V3TURBO
            else -> null
        }
    }

    /** Hardware legado (`CPU`/`NPU`/`HYBRID`) → rota ORT; ausente/inválido = `null`. */
    fun legacyHardwareRoute(raw: Any?): PreviewBlockRoute? {
        val value = (raw as? String)?.trim()?.uppercase() ?: return null
        return when (value) {
            "CPU" -> PreviewBlockRoute.ORT_CPU
            "NPU" -> PreviewBlockRoute.ORT_NPU
            "HYBRID" -> PreviewBlockRoute.ORT_HYBRID
            else -> null
        }
    }

    /**
     * Rota legada a partir do motor escolhido e do hardware, com a mesma
     * precedência de `WhisperSelectors.useOrt` (cpp explícito vence; depois o
     * ORT legado; depois o default ORT). Sem hardware salvo não há rota
     * explícita.
     */
    fun legacyRoute(legacy: Map<String, Any?>): PreviewBlockRoute? {
        val cpp = legacy[WhisperLegacy.KEY_ENGINE_CPP] as? Boolean
        val ort = legacy[WhisperLegacy.KEY_ENGINE_ORT] as? Boolean
        val useOrt = cpp?.not() ?: ort ?: true
        if (!useOrt) return PreviewBlockRoute.WHISPER_CPP
        return legacyHardwareRoute(legacy[WhisperLegacy.KEY_ORT_HARDWARE])
    }
}

