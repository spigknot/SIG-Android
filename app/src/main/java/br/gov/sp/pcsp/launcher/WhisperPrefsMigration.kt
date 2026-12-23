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
 * - o resultado é **só** o conjunto de escritas; a chamada real fica para a
 *   INT-5 (esta rodada não toca nas preferências antigas do aparelho).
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

/** Resultado da migração pura: rotas por chave de modelo e modo emulado. */
data class WhisperPrefsMigration(
    /** `WhisperLocalModel.key` → `PreviewBlockRoute.id`. */
    val routes: Map<String, String>,
    /** `null` = nada a gravar (ausente/inválido); default `true` permanece. */
    val emulated: Boolean?,
)

/** Implementação pura da migração descrita em [WhisperLegacy]. */
object WhisperPrefsMigrator {

    /**
     * @param legacy mapa bruto das chaves antigas (`SharedPreferences.getAll()`).
     * @param existingRoutes rotas novas já gravadas (`modelo` → `rota`).
     * @param existingEmulated valor novo já gravado do "Streaming emulado".
     */
    fun migrate(
        legacy: Map<String, Any?>,
        existingRoutes: Map<String, String> = emptyMap(),
        existingEmulated: Boolean? = null,
    ): WhisperPrefsMigration {
        val routes = LinkedHashMap<String, String>()
        for ((modelKey, route) in existingRoutes) {
            val model = WhisperLocalModel.fromKey(modelKey) ?: continue
            val parsed = LocalAsrSettings.parseWhisperRoute(route) ?: continue
            routes[model.key] = parsed.id
        }

        val model = legacyModel(legacy[WhisperLegacy.KEY_SELECTED_MODEL])
        val legacyRoute = legacyRoute(legacy)
        if (model != null && legacyRoute != null && model.key !in routes) {
            routes[model.key] = legacyRoute.id
        }

        val emulated = existingEmulated
            ?: (legacy[WhisperLegacy.KEY_LIVE_PREVIEW_BLOCKS] as? Boolean)

        return WhisperPrefsMigration(routes = routes, emulated = emulated)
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

