package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ASW5I — vacina do defeito ASW5H §3.1 (prefs não voltavam ao original).
 *
 * Causa provada na evidência ASW5H:
 * - `whisper.xml` final = original + `selected_model=v3Turbo` (hash 3915cd23…),
 *   chave gravada pelo `WhisperActivity` real em `refreshSelectors`; o guard
 *   antigo fotografava/restaurava só as 4 chaves que ele mesmo ajustava.
 * - `model_api_settings.xml` final (hash 4b45d7c2…) tem os MESMOS valores do
 *   original, mas reordenados pelo `SharedPreferences` no commit do restore
 *   (o XML original não estava na ordem canônica do HashMap).
 * - `asw5_prefs_restored` saía antes do `activity_destroy` da Activity real.
 */
class Asw5PrefsRestoreTest {

    private fun antes(): Map<String, Map<String, Any?>> = mapOf(
        "whisper" to mapOf(
            "vad_mode" to "none",
            "ort_hardware" to "CPU",
            "whisper_engine_cpp" to true,
        ),
        "model_api_settings" to mapOf(
            "history_text_model" to "IA-Proxy",
            "stt_keyword_profile" to "",
            "stt_keyword_profiles" to "[]",
            "statement_text_model" to "IA-Proxy",
        ),
    )

    /**
     * Estado ao fim do cenário live-ort: as 4 chaves ajustadas pelo guard MAIS
     * `selected_model` gravado pelo produto e o perfil de cadência.
     */
    private fun estadoDoCenario(): Map<String, Map<String, Any?>> = mapOf(
        "whisper" to mapOf(
            "vad_mode" to "none",
            "ort_hardware" to "NPU",
            "whisper_engine_cpp" to false,
            "live_stream_committer_enabled" to true,
            "selected_model" to "v3Turbo",
        ),
        "model_api_settings" to mapOf(
            "history_text_model" to "IA-Proxy",
            "stt_keyword_profile" to "",
            "stt_keyword_profiles" to "[]",
            "statement_text_model" to "IA-Proxy",
            "live_cadence_profile" to "FAST",
        ),
    )

    @Test
    fun `restauracao antiga das quatro chaves deixa selected model do produto`() {
        val original = antes()
        val cenario = estadoDoCenario()
        // Reproduz o restore ANTIGO: só key/profile/cpp/ort_hardware.
        val legado: Map<String, Map<String, Any?>> = cenario.mapValues { (nome, valores) ->
            val m = valores.toMutableMap()
            if (nome == "whisper") {
                m.remove("live_stream_committer_enabled")
                m["ort_hardware"] = "CPU"
                m["whisper_engine_cpp"] = true
            } else if (nome == "model_api_settings") {
                m.remove("live_cadence_profile")
            }
            m
        }
        val divergenciasLegado = Asw5PrefsRestore.mismatches(original, legado)
        assertEquals(
            "o restore de 4 chaves deixava selected_model no whisper.xml",
            listOf("whisper.selected_model"),
            divergenciasLegado.map { "${it.prefs}.${it.key}" },
        )
        assertEquals("v3Turbo", divergenciasLegado.single().actual)

        // O plano novo usa o snapshot COMPLETO e zera a divergência.
        val plano = Asw5PrefsRestore.plan(original, cenario)
        val restaurado = Asw5PrefsRestore.applyPlan(plano, cenario)
        assertTrue(Asw5PrefsRestore.mismatches(original, restaurado).isEmpty())
        assertEquals(setOf("live_stream_committer_enabled", "selected_model"), plano.remove["whisper"])
        assertEquals(setOf("live_cadence_profile"), plano.remove["model_api_settings"])
        assertEquals(mapOf("ort_hardware" to "CPU", "whisper_engine_cpp" to true), plano.put["whisper"])
        assertTrue(plano.put["model_api_settings"].isNullOrEmpty())
    }

    @Test
    fun `mesmos valores em ordem diferente de xml nao sao divergencia semantica`() {
        val original = antes()
        // model_api_settings como o SharedPreferences grava (HashMap cap16):
        // history, statement, stt_keyword_profile, stt_keyword_profiles.
        val reordenado = mapOf(
            "whisper" to original.getValue("whisper"),
            "model_api_settings" to linkedMapOf(
                "history_text_model" to "IA-Proxy",
                "statement_text_model" to "IA-Proxy",
                "stt_keyword_profile" to "",
                "stt_keyword_profiles" to "[]",
            ),
        )
        assertTrue(
            "ordem de XML não é valor: o restore semântico está correto",
            Asw5PrefsRestore.mismatches(original, reordenado).isEmpty(),
        )
        assertTrue(Asw5PrefsRestore.plan(original, reordenado).isEmpty)
    }

    @Test
    fun `so fica quiescente com activity destroy e worker finished do mesmo inst`() {
        val uiFinal = """{"ts":10,"inst":2,"event":"ui_final"}"""
        val destroy2 = """{"ts":20,"inst":2,"event":"activity_destroy","finishing":true}"""
        val worker2 = """{"ts":30,"inst":2,"event":"worker_finished","gen":3}"""
        val destroyOutro = """{"ts":21,"inst":3,"event":"activity_destroy","finishing":true}"""
        val workerOutro = """{"ts":31,"inst":3,"event":"worker_finished","gen":4}"""

        // ASW5H: restore saía aqui, logo no ui_final, antes do destroy.
        assertFalse(Asw5PrefsRestore.settled("$uiFinal\n$destroyOutro\n$workerOutro", 2))
        // Só destroy: a Activity já não escreve prefs, mas o critério completo
        // ainda exige o worker.
        assertTrue(Asw5PrefsRestore.destroyed("$uiFinal\n$destroy2", 2))
        assertFalse(Asw5PrefsRestore.settled("$uiFinal\n$destroy2", 2))
        // worker_finished de outro inst não satisfaz o pareamento.
        assertFalse(Asw5PrefsRestore.settled("$uiFinal\n$destroy2\n$workerOutro", 2))
        assertTrue(Asw5PrefsRestore.settled("$uiFinal\n$worker2\n$destroy2", 2))
    }
}
