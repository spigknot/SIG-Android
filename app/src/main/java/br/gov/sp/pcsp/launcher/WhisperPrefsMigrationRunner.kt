package br.gov.sp.pcsp.launcher

import android.content.Context

/**
 * INT-5 §4 — execução única da migração das preferências antigas do Whisper.
 *
 * Lê `SharedPreferences("whisper")` (`selected_model`, `ort_hardware`, motor e
 * `live_preview_blocks_enabled`) e grava em `LocalAsrSettings` (arquivo
 * `model_api_settings`) **só o que ainda não foi escolhido na tela nova**:
 *
 * - `selected_model` → `stt.rest.id` e `stt.stream.id` (os dois seletores);
 * - motor + hardware → `stt.whisper.<modelo>.route` (grava mesmo se a rota
 *   ainda não estiver pronta: o seletor mostra o modelo indisponível);
 * - `live_preview_blocks_enabled` → `stt.whisper.emulated`.
 *
 * `whisper_threads` **não** é migrada: já é a mesma chave lida pelo produto
 * (`WhisperOrtRoute.threadsEfetivos`). O arquivo antigo `whisper` não é
 * apagado nem alterado — threads e motor continuam lendo dele.
 *
 * Roda na abertura do app ([SigApplication]), fora de qualquer tela, uma vez
 * por instalação (versão própria em `stt.whisper.migration.version`). Rodar
 * duas vezes não muda nada na segunda. [runOnAppOpen] garante que falha de
 * leitura/gravação nunca derruba o app.
 */
object WhisperPrefsMigrationRunner {

    /** Roda a migração se a versão gravada ainda for menor que a atual. */
    fun runIfNeeded(context: Context): Boolean {
        if (LocalAsrSettings.whisperMigrationVersion() >= LocalAsrSettings.WHISPER_MIGRATION_VERSION) {
            return false
        }
        val legacy = context.getSharedPreferences(WhisperLegacy.PREFS_NAME, Context.MODE_PRIVATE).all
        val existingRouteKeys = WhisperLocalModel.entries
            .filter { LocalAsrSettings.whisperRouteId(it) != null }
            .map { it.key }
            .toSet()
        val plan = WhisperPrefsMigrator.plan(
            legacy = legacy,
            existingRouteKeys = existingRouteKeys,
            existingEmulated = LocalAsrSettings.whisperEmulatedStored(),
            existingRestId = LocalAsrSettings.restIdStored(),
            existingStreamId = LocalAsrSettings.streamIdStored(),
        )
        LocalAsrSettings.applyWhisperMigration(plan)
        return true
    }

    /** Ponto de abertura do app: nunca propaga exceção. */
    fun runOnAppOpen(context: Context): Boolean =
        runCatching { runIfNeeded(context) }.getOrDefault(false)
}
