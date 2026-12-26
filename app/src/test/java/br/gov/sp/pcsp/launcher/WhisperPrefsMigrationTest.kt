package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INT-1 §3.5/§4.6 — migração pura das chaves antigas do Whisper
 * (`SharedPreferences("whisper")`) para `LocalAsrSettings`, exaustiva sobre
 * ausente/válida/inválida, com e sem chaves novas.
 */
class WhisperPrefsMigrationTest {

    private fun key(m: String?, h: String?, cpp: Any?, ort: Any?, live: Any?) = mapOf(
        WhisperLegacy.KEY_SELECTED_MODEL to m,
        WhisperLegacy.KEY_ORT_HARDWARE to h,
        WhisperLegacy.KEY_ENGINE_CPP to cpp,
        WhisperLegacy.KEY_ENGINE_ORT to ort,
        WhisperLegacy.KEY_LIVE_PREVIEW_BLOCKS to live,
    )

    @Test
    fun chavesNovasUsamOformatoExatoDaDecisao() {
        assertEquals(
            mapOf(
                "tiny" to "stt.whisper.tiny.route",
                "base" to "stt.whisper.base.route",
                "small" to "stt.whisper.small.route",
                "v3turbo" to "stt.whisper.v3turbo.route",
            ),
            WhisperLocalModel.entries.associate { it.key to LocalAsrSettings.whisperRouteKey(it) },
        )
        assertEquals("stt.whisper.emulated", LocalAsrSettings.KEY_WHISPER_EMULATED)
        assertTrue(LocalAsrSettings.WHISPER_EMULATED_DEFAULT)
        assertTrue(LocalAsrSettings.whisperEmulated(null))
        assertTrue(LocalAsrSettings.whisperEmulated(true))
        assertFalse(LocalAsrSettings.whisperEmulated(false))
        assertEquals(
            listOf(
                PreviewBlockRoute.WHISPER_CPP, PreviewBlockRoute.ORT_CPU,
                PreviewBlockRoute.ORT_NPU, PreviewBlockRoute.ORT_HYBRID,
            ),
            PreviewBlockRoute.entries.map { LocalAsrSettings.parseWhisperRoute(it.id) },
        )
        assertNull(LocalAsrSettings.parseWhisperRoute("rota-x"))
        assertNull(LocalAsrSettings.parseWhisperRoute(null))
    }

    @Test
    fun migracaoExaustivaPreservaEscolhaSemInventarRota() {
        val models = listOf<Any?>(null, "", "tiny", "base", "small", "v3Turbo", "ggml-small.bin", "banana", 42)
        val hardwares = listOf<Any?>(null, "", "CPU", "NPU", "HYBRID", "cpu", "GPU", 7)
        val cpps = listOf<Any?>(null, true, false, "true", 1)
        val orts = listOf<Any?>(null, true, false, "false", 1)
        val lives = listOf<Any?>(null, true, false, "true", 0)
        var combos = 0
        for (m in models) for (h in hardwares) for (cpp in cpps) for (ort in orts) for (live in lives) {
            combos++
            val result = WhisperPrefsMigrator.migrate(key(m as? String, h as? String, cpp, ort, live))

            val model = WhisperPrefsMigrator.legacyModel(m)
            val cppBool = cpp as? Boolean
            val ortBool = ort as? Boolean
            val useOrt = cppBool?.not() ?: ortBool ?: true
            val hardware = WhisperPrefsMigrator.legacyHardwareRoute(h)
            val expectedRoute = when {
                model == null -> null
                !useOrt -> PreviewBlockRoute.WHISPER_CPP
                hardware != null -> hardware
                else -> null
            }
            if (expectedRoute == null) {
                assertTrue("modelo=$m hardware=$h cpp=$cpp ort=$ort: nada inventado $result",
                    result.routes.isEmpty())
            } else {
                assertEquals(
                    "modelo=$m hardware=$h cpp=$cpp ort=$ort",
                    mapOf(model!!.key to expectedRoute.id),
                    result.routes,
                )
            }
            assertEquals(live as? Boolean, result.emulated)
        }
        assertTrue("combinações cobertas: $combos", combos >= 9 * 8 * 5 * 5 * 5)
    }

    @Test
    fun motorEhardwareSeguemAPrecedenciaAntiga() {
        // cpp=false liga ORT; hardware escolhe a rota.
        assertEquals(
            PreviewBlockRoute.ORT_CPU,
            WhisperPrefsMigrator.migrate(
                key("v3Turbo", "CPU", cpp = false, ort = null, live = null),
            ).routes["v3turbo"]?.let(LocalAsrSettings::parseWhisperRoute),
        )
        assertEquals(
            PreviewBlockRoute.ORT_NPU,
            WhisperPrefsMigrator.migrate(
                key("tiny", "NPU", cpp = false, ort = null, live = null),
            ).routes["tiny"]?.let(LocalAsrSettings::parseWhisperRoute),
        )
        assertEquals(
            PreviewBlockRoute.ORT_HYBRID,
            WhisperPrefsMigrator.migrate(
                key("v3Turbo", "HYBRID", cpp = null, ort = null, live = null),
            ).routes["v3turbo"]?.let(LocalAsrSettings::parseWhisperRoute),
        )
        // cpp=true vence o ORT legado e o hardware.
        assertEquals(
            PreviewBlockRoute.WHISPER_CPP,
            WhisperPrefsMigrator.migrate(
                key("v3Turbo", "NPU", cpp = true, ort = true, live = null),
            ).routes["v3turbo"]?.let(LocalAsrSettings::parseWhisperRoute),
        )
        // O legado `whisper_engine_ort=false` é whisper.cpp.
        assertEquals(
            PreviewBlockRoute.WHISPER_CPP,
            WhisperPrefsMigrator.migrate(
                key("base", "CPU", cpp = null, ort = false, live = null),
            ).routes["base"]?.let(LocalAsrSettings::parseWhisperRoute),
        )
        // ORT sem hardware salvo: não há rota explícita (nada é eleito).
        assertTrue(
            WhisperPrefsMigrator.migrate(
                key("small", null, cpp = null, ort = null, live = null),
            ).routes.isEmpty(),
        )
        // Hardware salvo com ORT default (motor ausente) ainda é escolha válida.
        assertEquals(
            PreviewBlockRoute.ORT_NPU,
            WhisperPrefsMigrator.migrate(
                key("small", "NPU", cpp = null, ort = null, live = null),
            ).routes["small"]?.let(LocalAsrSettings::parseWhisperRoute),
        )
    }

    @Test
    fun preferenciaDoStreamingEmuladoSobreviveEAusenteFicaDefault() {
        assertNull(WhisperPrefsMigrator.migrate(key(null, null, null, null, null)).emulated)
        assertEquals(false, WhisperPrefsMigrator.migrate(key(null, null, null, null, false)).emulated)
        assertEquals(true, WhisperPrefsMigrator.migrate(key(null, null, null, null, true)).emulated)
        assertNull("valor inválido não vira preferência", WhisperPrefsMigrator.migrate(
            key(null, null, null, null, "false"),
        ).emulated)
        // Default efetivo continua true quando nada foi migrado.
        assertTrue(LocalAsrSettings.whisperEmulated(null))
        // Chave nova já existente vence a antiga.
        assertEquals(false, WhisperPrefsMigrator.migrate(
            key(null, null, null, null, true), existingEmulated = false,
        ).emulated)
    }

    @Test
    fun chavesNovasExistentesNuncaSaoSobrescritas() {
        val existing = mapOf(
            "tiny" to PreviewBlockRoute.ORT_CPU.id,
            "v3turbo" to PreviewBlockRoute.ORT_HYBRID.id,
        )
        val result = WhisperPrefsMigrator.migrate(
            key("v3Turbo", "CPU", cpp = true, ort = null, live = true),
            existingRoutes = existing,
        )
        assertEquals("rota nova do Turbo preservada", PreviewBlockRoute.ORT_HYBRID.id, result.routes["v3turbo"])
        assertEquals(PreviewBlockRoute.ORT_CPU.id, result.routes["tiny"])
        assertEquals(true, result.emulated)
        // Chave nova inválida não é promovida a rota por acidente.
        val invalida = WhisperPrefsMigrator.migrate(
            key(null, null, null, null, null), existingRoutes = mapOf("tiny" to "rota-x"),
        )
        assertTrue(invalida.routes.isEmpty())
    }

    @Test
    fun rotuloOuArquivoLegadoViraOModeloCorreto() {
        assertEquals(WhisperLocalModel.TINY, WhisperPrefsMigrator.legacyModel("tiny"))
        assertEquals(WhisperLocalModel.BASE, WhisperPrefsMigrator.legacyModel("ggml-base.bin"))
        assertEquals(WhisperLocalModel.SMALL, WhisperPrefsMigrator.legacyModel("ggml-small.bin"))
        assertEquals(WhisperLocalModel.V3TURBO, WhisperPrefsMigrator.legacyModel("v3Turbo"))
        assertEquals(
            WhisperLocalModel.V3TURBO,
            WhisperPrefsMigrator.legacyModel("ggml-large-v3-turbo.bin"),
        )
        assertNull(WhisperPrefsMigrator.legacyModel("baseado"))
        assertNull(WhisperPrefsMigrator.legacyModel("ggml-turbo-q5.bin"))
        assertNull(WhisperPrefsMigrator.legacyModel(42))
    }

    @Test
    fun migracaoEGravadaNaAberturaPeloRunnerUmaVezComVersaoPropria() {
        // INT-5 §4: a migração passou a ser gravada pelo runner da abertura do
        // app, uma vez, com versão própria, sem apagar o arquivo antigo;
        // LocalAsrSettings continua sem ler o arquivo antigo e o seam puro
        // continua sem Android.
        val src = listOf(java.io.File("src/main"), java.io.File("app/src/main"))
            .first { it.isDirectory }
        val dir = java.io.File(src, "java/br/gov/sp/pcsp/launcher")
        val settings = java.io.File(dir, "LocalAsrSettings.kt").readText()
        assertFalse(settings.contains("getSharedPreferences(WhisperLegacy.PREFS_NAME"))
        assertFalse("LocalAsrSettings não lê o arquivo antigo whisper", settings.contains("\"whisper\""))
        val migration = java.io.File(dir, "WhisperPrefsMigration.kt").readText()
        assertFalse("o seam puro não importa Android", migration.contains("import android."))
        val runner = java.io.File(dir, "WhisperPrefsMigrationRunner.kt").readText()
        assertTrue("o runner lê o arquivo antigo", runner.contains("getSharedPreferences(WhisperLegacy.PREFS_NAME"))
        assertFalse("o runner não apaga o arquivo antigo", runner.contains("deleteSharedPreferences"))
        assertFalse("o runner não escreve no arquivo antigo", runner.contains(".edit()"))
        assertTrue("versão própria da migração", settings.contains("KEY_WHISPER_MIGRATION_VERSION"))
        val app = java.io.File(dir, "SigApplication.kt").readText()
        assertTrue("roda na abertura do app", app.contains("WhisperPrefsMigrationRunner.runOnAppOpen("))
        assertTrue(LocalAsrCatalog.WHISPER_PRODUCT_ENABLED)
    }
}



