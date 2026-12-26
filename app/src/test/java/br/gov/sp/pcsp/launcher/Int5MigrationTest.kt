package br.gov.sp.pcsp.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INT-5 §4 — migração única das preferências antigas do Whisper (arquivo
 * `whisper`) para as chaves novas (`LocalAsrSettings`): cada linha da tabela,
 * escolha nova vencendo, valor inválido, rota não pronta e idempotência.
 * As preferências novas são simuladas num mapa (preferências falsas).
 */
class Int5MigrationTest {

    private val mainSrc: File =
        listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun launcher(name: String) =
        File(mainSrc, "java/br/gov/sp/pcsp/launcher/$name")

    private fun legacy(
        model: Any? = null,
        hardware: Any? = null,
        cpp: Any? = null,
        ort: Any? = null,
        live: Any? = null,
        threads: Any? = null,
    ): Map<String, Any?> = mapOf(
        WhisperLegacy.KEY_SELECTED_MODEL to model,
        WhisperLegacy.KEY_ORT_HARDWARE to hardware,
        WhisperLegacy.KEY_ENGINE_CPP to cpp,
        WhisperLegacy.KEY_ENGINE_ORT to ort,
        WhisperLegacy.KEY_LIVE_PREVIEW_BLOCKS to live,
        "whisper_threads" to threads,
    )

    /** `plan` a partir das chaves novas que existem no mapa (preferências falsas). */
    private fun planFor(legacy: Map<String, Any?>, novo: Map<String, Any?>): WhisperMigrationPlan =
        WhisperPrefsMigrator.plan(
            legacy = legacy,
            existingRouteKeys = WhisperLocalModel.entries
                .filter { novo.containsKey(LocalAsrSettings.whisperRouteKey(it)) }
                .map { it.key }
                .toSet(),
            existingEmulated = novo[LocalAsrSettings.KEY_WHISPER_EMULATED] as? Boolean,
            existingRestId = novo[LocalAsrSettings.KEY_REST_ID] as? String,
            existingStreamId = novo[LocalAsrSettings.KEY_STREAM_ID] as? String,
        )

    private fun applyPlan(novo: MutableMap<String, Any?>, plan: WhisperMigrationPlan) {
        for ((key, route) in plan.routes) {
            novo[LocalAsrSettings.whisperRouteKey(WhisperLocalModel.fromKey(key)!!)] = route
        }
        plan.emulated?.let { novo[LocalAsrSettings.KEY_WHISPER_EMULATED] = it }
        plan.restId?.let { novo[LocalAsrSettings.KEY_REST_ID] = it }
        plan.streamId?.let { novo[LocalAsrSettings.KEY_STREAM_ID] = it }
    }

    // ------------------------------------------------------------ linha 1

    @Test
    fun item1_selectedModelPreencheOsDoisSeletoresQuandoAusentes() {
        assertEquals(
            "tiny vira o ID offline no branco e o ID stream no vermelho",
            WhisperLocalModel.TINY.offlineId,
            WhisperPrefsMigrator.plan(legacy(model = "tiny")).restId,
        )
        assertEquals(
            WhisperLocalModel.TINY.streamId,
            WhisperPrefsMigrator.plan(legacy(model = "tiny")).streamId,
        )
        for ((rotulo, modelo) in listOf(
            "base" to WhisperLocalModel.BASE,
            "ggml-small.bin" to WhisperLocalModel.SMALL,
            "v3Turbo" to WhisperLocalModel.V3TURBO,
            "ggml-large-v3-turbo.bin" to WhisperLocalModel.V3TURBO,
        )) {
            val p = WhisperPrefsMigrator.plan(legacy(model = rotulo))
            assertEquals("modelo $rotulo no seletor branco", modelo.offlineId, p.restId)
            assertEquals("modelo $rotulo no seletor vermelho", modelo.streamId, p.streamId)
        }
    }

    @Test
    fun item1_escolhaNovaDosSeletoresVence() {
        val ambos = WhisperPrefsMigrator.plan(
            legacy(model = "tiny"),
            existingRestId = LocalAsrCatalog.TAGARELA_ID,
            existingStreamId = LocalAsrCatalog.N560_ID,
        )
        assertNull("seletor branco já escolhido não é sobrescrito", ambos.restId)
        assertNull("seletor vermelho já escolhido não é sobrescrito", ambos.streamId)

        val soBranco = WhisperPrefsMigrator.plan(
            legacy(model = "tiny"),
            existingRestId = LocalAsrCatalog.TAGARELA_ID,
        )
        assertNull(soBranco.restId)
        assertEquals("o vermelho, ausente, ainda recebe o modelo", WhisperLocalModel.TINY.streamId, soBranco.streamId)
    }

    // ------------------------------------------------------------ linha 2

    @Test
    fun item2_motorEHardwareViramARotaDoModelo() {
        assertEquals(
            "whisper.cpp quando o motor antigo era ele",
            mapOf("tiny" to "whisper.cpp"),
            WhisperPrefsMigrator.plan(legacy(model = "tiny", hardware = "NPU", cpp = true)).routes,
        )
        assertEquals(
            "ORT legado false = whisper.cpp",
            mapOf("tiny" to "whisper.cpp"),
            WhisperPrefsMigrator.plan(legacy(model = "tiny", hardware = "CPU", ort = false)).routes,
        )
        assertEquals(
            "ORT + CPU",
            mapOf("tiny" to "ort-cpu"),
            WhisperPrefsMigrator.plan(legacy(model = "tiny", hardware = "CPU", ort = true)).routes,
        )
        assertEquals(
            "ORT + NPU (motor ausente = ORT default)",
            mapOf("tiny" to "ort-npu"),
            WhisperPrefsMigrator.plan(legacy(model = "tiny", hardware = "NPU")).routes,
        )
        assertEquals(
            "ORT + HYBRID",
            mapOf("v3turbo" to "ort-hybrid"),
            WhisperPrefsMigrator.plan(legacy(model = "v3Turbo", hardware = "HYBRID", cpp = false)).routes,
        )
        assertTrue(
            "sem hardware salvo não há rota explícita",
            WhisperPrefsMigrator.plan(legacy(model = "small")).routes.isEmpty(),
        )
    }

    @Test
    fun item2_rotaEGravadaMesmoNaoProntaESeletorMostraIndisponivelComMotivo() {
        val plan = WhisperPrefsMigrator.plan(legacy(model = "tiny", hardware = "CPU", ort = true))
        assertEquals("a rota é gravada mesmo sem pacote instalado", "ort-cpu", plan.routes["tiny"])

        // Fatos de um aparelho compatível sem nenhum pacote: a rota gravada
        // existe, mas não está pronta.
        val facts = WhisperRouteFacts(
            abi = "arm64-v8a",
            sdkInt = 34,
            socModel = "SM8850",
            socManufacturer = "Qualcomm",
            packageStates = emptyMap(),
        )
        val choice = WhisperSelectorPolicy.choice(WhisperLocalModel.TINY, facts, plan.routes["tiny"])
        assertTrue("esperava Unavailable, veio $choice", choice is WhisperSelectorPolicy.RouteChoice.Unavailable)
        val reason = (choice as WhisperSelectorPolicy.RouteChoice.Unavailable).reason
        assertTrue("o motivo aponta a rota gravada: $reason", reason.contains("rota gravada indisponível"))
        assertTrue("o motivo diz o que falta: $reason", reason.contains("falta"))
    }

    @Test
    fun item2_rotaNovaExistenteNuncaESobrescrita() {
        val plan = WhisperPrefsMigrator.plan(
            legacy(model = "tiny", hardware = "NPU"),
            existingRouteKeys = setOf("tiny"),
        )
        assertTrue("rota já gravada (válida ou não) vence o legado", plan.routes.isEmpty())
        assertEquals(
            "o modelo ainda preenche os seletores que faltam",
            WhisperLocalModel.TINY.offlineId,
            plan.restId,
        )
        val comOutraRota = WhisperPrefsMigrator.plan(
            legacy(model = "tiny", hardware = "NPU"),
            existingRouteKeys = setOf("v3turbo"),
        )
        assertEquals(mapOf("tiny" to "ort-npu"), comOutraRota.routes)
    }

    // ------------------------------------------------------------ linha 3

    @Test
    fun item3_emuladoSoQuandoANovaNaoExiste() {
        assertEquals(false, WhisperPrefsMigrator.plan(legacy(model = "tiny", live = false)).emulated)
        assertEquals(true, WhisperPrefsMigrator.plan(legacy(model = "tiny", live = true)).emulated)
        assertNull(
            "valor antigo inválido é ignorado",
            WhisperPrefsMigrator.plan(legacy(model = "tiny", live = "false")).emulated,
        )
        assertNull(
            "escolha nova vence",
            WhisperPrefsMigrator.plan(legacy(model = "tiny", live = false), existingEmulated = true).emulated,
        )
        assertNull(
            "escolha nova false também vence",
            WhisperPrefsMigrator.plan(legacy(model = "tiny", live = true), existingEmulated = false).emulated,
        )
    }

    // ------------------------------------------------------------ linha 4

    @Test
    fun item4_threadsNaoMigraEJAMesmaChaveDoProduto() {
        val p = WhisperPrefsMigrator.plan(legacy(model = "tiny", hardware = "CPU", threads = 6))
        assertEquals("o plano migra modelo/rota, não threads", "ort-cpu", p.routes["tiny"])
        assertTrue(
            "o plano não tem campo de threads",
            WhisperMigrationPlan::class.java.declaredFields.none { it.name.contains("thread", ignoreCase = true) },
        )
        val ortRoute = launcher("WhisperOrtRoute.kt").readText()
        assertTrue("o produto lê whisper_threads", ortRoute.contains("PREF_THREADS = \"whisper_threads\""))
        assertTrue(
            "lê do mesmo arquivo antigo whisper",
            ortRoute.contains("getSharedPreferences(\"whisper\", Context.MODE_PRIVATE)"),
        )
        fun codigo(text: String) = text.lines().filterNot {
            val t = it.trimStart()
            t.startsWith("*") || t.startsWith("//") || t.startsWith("/*")
        }.joinToString("\n")
        assertFalse("a migração não toca em whisper_threads", codigo(launcher("WhisperPrefsMigrationRunner.kt").readText()).contains("whisper_threads"))
        assertFalse("LocalAsrSettings não toca em whisper_threads", codigo(launcher("LocalAsrSettings.kt").readText()).contains("whisper_threads"))
    }

    // -------------------------------------------------- valor inválido

    @Test
    fun valorAntigoInvalidoOuModeloDesconhecidoEhIgnorado() {
        val p = WhisperPrefsMigrator.plan(
            legacy(model = "banana", hardware = "GPU", cpp = "true", ort = 1, live = "false"),
        )
        assertTrue("nada pode ser migrado: $p", p.isEmpty)
        val q = WhisperPrefsMigrator.plan(legacy(model = 42, hardware = 7, live = 0))
        assertTrue("tipos errados também são ignorados: $q", q.isEmpty)
        val r = WhisperPrefsMigrator.plan(legacy(model = "tiny", hardware = "GPU"))
        assertTrue("hardware inválido não inventa rota", r.routes.isEmpty())
        assertEquals(
            "o modelo válido ainda vai para os dois seletores",
            WhisperLocalModel.TINY.offlineId,
            r.restId,
        )
    }

    // -------------------------------------------------- idempotência

    @Test
    fun segundaExecucaoNaoMudaNada() {
        val legado = legacy(model = "tiny", hardware = "NPU", live = false, threads = 6)
        val novo = LinkedHashMap<String, Any?>()

        val primeira = planFor(legado, novo)
        assertFalse("primeira execução tem escritas", primeira.isEmpty)
        applyPlan(novo, primeira)
        assertEquals("ort-npu", novo[LocalAsrSettings.whisperRouteKey(WhisperLocalModel.TINY)])
        assertEquals(WhisperLocalModel.TINY.offlineId, novo[LocalAsrSettings.KEY_REST_ID])
        assertEquals(WhisperLocalModel.TINY.streamId, novo[LocalAsrSettings.KEY_STREAM_ID])
        assertEquals(false, novo[LocalAsrSettings.KEY_WHISPER_EMULATED])

        val depois = novo.toMap()
        val segunda = planFor(legado, novo)
        assertTrue("a segunda execução não tem escritas: $segunda", segunda.isEmpty)
        applyPlan(novo, segunda)
        assertEquals("estado idêntico depois da segunda", depois, novo.toMap())
    }

    @Test
    fun runnerTemVersaoPropriaEGravaSoNaAbertura() {
        val runner = launcher("WhisperPrefsMigrationRunner.kt").readText()
        assertTrue(
            "porta pela versão própria antes de ler/migrar",
            runner.contains("whisperMigrationVersion() >= LocalAsrSettings.WHISPER_MIGRATION_VERSION"),
        )
        assertTrue("ponto de abertura não propaga exceção", runner.contains("runCatching"))
        val settings = launcher("LocalAsrSettings.kt").readText()
        assertTrue(
            "chave da versão própria",
            settings.contains("KEY_WHISPER_MIGRATION_VERSION = \"stt.whisper.migration.version\""),
        )
        val app = launcher("SigApplication.kt").readText()
        assertTrue("roda na abertura do app", app.contains("WhisperPrefsMigrationRunner.runOnAppOpen(applicationContext)"))
    }
}
