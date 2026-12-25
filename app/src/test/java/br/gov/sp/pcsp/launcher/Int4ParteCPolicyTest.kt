package br.gov.sp.pcsp.launcher

import br.gov.sp.pcsp.launcher.livestream.PreviewBlockRoute
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * INT-4 §4 — provas de unidade do núcleo da tela de modelos locais: chave
 * única por modelo, plano de instalação deduplicado (compartilhado uma vez,
 * rota incompatível sem download), remoção com arquivo compartilhado, remoção
 * de versão ORT sem `active` órfão e download ggml com cancelamento, retomada
 * e SHA-256 (servidor local controlado).
 */
class Int4ParteCPolicyTest {
    @get:Rule val temp = TemporaryFolder()

    private fun facts(
        states: Map<String, WhisperPackageState> = emptyMap(),
        abi: String = "x86_64",
        sdkInt: Int = 36,
        manufacturer: String? = null,
    ) = WhisperRouteFacts(
        abi = abi, sdkInt = sdkInt, socModel = null, socManufacturer = manufacturer,
        packageStates = states,
    )

    @Test
    fun chaveUnicaDoModeloValeParaOsDoisUsos() {
        val cardsOffline = LocalAsrModelCards.forCategory(
            LocalAsrModelCards.CATEGORY_OFFLINE, includeWhisper = true,
        ).filter { it.backend == "whisper" }
        val cardsStream = LocalAsrModelCards.forCategory(
            LocalAsrModelCards.CATEGORY_STREAMING, includeWhisper = true,
        ).filter { it.backend == "whisper" }
        assertEquals(WhisperLocalModel.entries.size, cardsOffline.size)
        assertEquals(WhisperLocalModel.entries.size, cardsStream.size)
        for (model in WhisperLocalModel.entries) {
            val off = cardsOffline.single { it.modelId == model.offlineId }
            val stream = cardsStream.single { it.modelId == model.streamId }
            assertEquals("um modelo, dois usos", off.packageId, stream.packageId)
            assertEquals(WhisperModelKey.forModel(model), off.packageId)
        }
        val keys = WhisperLocalModel.entries.map { WhisperModelKey.forModel(it) }
        assertEquals("chave por modelo, nunca por categoria", keys.size, keys.toSet().size)
        assertEquals(
            WhisperModelKey.forModel(WhisperLocalModel.BASE),
            WhisperModelKey.packageId(WhisperLocalModel.BASE.streamId),
        )
        assertEquals("outro pacote passa intacto", "qualcomm-npu", WhisperModelKey.packageId("qualcomm-npu"))
    }

    @Test
    fun planoDeInstalacaoDeduplicaCompartilhadoESomaSemRepeticao() {
        val whisperCpp = WhisperInstallPlanner.forRoute(
            WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP,
            facts(),
            mapOf(
                "ggml:base" to WhisperPackageFact(WhisperPackageState.AUSENTE, 100L),
                "native" to WhisperPackageFact(WhisperPackageState.PRESENTE, 200L),
                "silero" to WhisperPackageFact(WhisperPackageState.CORROMPIDO, 50L),
            ),
        )
        assertTrue(whisperCpp.compatible)
        assertEquals(3, whisperCpp.packages.size)
        assertEquals(listOf("ggml:base", "silero"), whisperCpp.filesToDownload.map { it.id })
        assertEquals(350L, whisperCpp.totalBytes)
        assertEquals(200L, whisperCpp.presentBytes)
        assertEquals("só o que falta baixar", 150L, whisperCpp.remainingBytes)
        assertTrue("compartilhado presente não volta a baixar", whisperCpp.packages.single { it.id == "native" }.present)

        val todas = WhisperInstallPlanner.forRoutes(
            listOf(
                WhisperLocalModel.BASE to PreviewBlockRoute.WHISPER_CPP,
                WhisperLocalModel.BASE to PreviewBlockRoute.ORT_CPU,
                WhisperLocalModel.BASE to PreviewBlockRoute.WHISPER_CPP,
            ),
            facts(),
            mapOf(
                "ggml:base" to WhisperPackageFact(WhisperPackageState.AUSENTE, 100L),
                "native" to WhisperPackageFact(WhisperPackageState.AUSENTE, 200L),
                "silero" to WhisperPackageFact(WhisperPackageState.AUSENTE, 50L),
                "ort-model:${WhisperLocalModel.BASE.ortModel}" to
                    WhisperPackageFact(WhisperPackageState.AUSENTE, 40L),
            ),
        )
        val ids = todas.map { it.id }
        assertEquals("cada pacote entra uma vez", ids.size, ids.toSet().size)
        assertEquals("compartilhado entre rotas não duplica", 390L, todas.sumOf { it.bytes })
        assertEquals(1, ids.count { it == "native" })
        assertEquals(1, ids.count { it == "silero" })
    }

    @Test
    fun rotaNaoFicaProntaComArquivoGgmlIncompleto() {
        val file = File(temp.root, "ggml-tiny.bin")
        file.writeBytes(ByteArray(100))
        val incompleto = WhisperLocalRouteFacts.ggmlStateOf(file, 200L)
        assertEquals(WhisperPackageState.CORROMPIDO, incompleto)
        val facts = facts(mapOf("ggml:tiny" to incompleto))
        val decision = WhisperLocalRoutes.decide(
            WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, facts,
        )
        assertTrue("arquivo incompleto não pode deixar a rota PRONTA", decision.status != WhisperRouteStatus.PRONTA)
        val plan = WhisperInstallPlanner.forRoute(
            WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP, facts,
            mapOf(
                "ggml:tiny" to WhisperPackageFact(incompleto, 200L),
                "native" to WhisperPackageFact(WhisperPackageState.PRESENTE, 1L),
                "silero" to WhisperPackageFact(WhisperPackageState.PRESENTE, 1L),
            ),
        )
        assertEquals("o arquivo incompleto volta para a fila de download", 1, plan.filesToDownload.count { it.id == "ggml:tiny" })
        assertTrue(plan.remainingBytes >= 200L)

        file.writeBytes(ByteArray(200) { 7 })
        val completo = WhisperLocalRouteFacts.ggmlStateOf(file, 200L)
        assertEquals(WhisperPackageState.PRESENTE, completo)
        assertEquals(
            WhisperRouteStatus.PRONTA,
            WhisperLocalRoutes.decide(
                WhisperLocalModel.TINY, PreviewBlockRoute.WHISPER_CPP,
                facts(mapOf(
                    "ggml:tiny" to completo,
                    "native" to WhisperPackageState.PRESENTE,
                    "silero" to WhisperPackageState.PRESENTE,
                )),
            ).status,
        )
    }

    @Test
    fun rotaIncompativelNaoOfereceDownload() {
        val plan = WhisperInstallPlanner.forRoute(
            WhisperLocalModel.BASE, PreviewBlockRoute.ORT_NPU,
            facts(manufacturer = "Google"),
            mapOf("native" to WhisperPackageFact(WhisperPackageState.AUSENTE, 100L)),
        )
        assertFalse(plan.compatible)
        assertTrue(plan.packages.isEmpty())
        assertTrue(plan.filesToDownload.isEmpty())
        assertEquals(0L, plan.totalBytes)
        assertNotNull("motivo claro da incompatibilidade", plan.blockedReason)
        assertTrue(plan.blockedReason!!.contains("Qualcomm"))
    }

    @Test
    fun remocaoDeRotaMantemCompartilhadoEliberaSoOExclusivo() {
        val reqs = WhisperLocalRoutes.packagesFor(WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP)
        val sizes = mapOf("ggml:base" to 100L, "native" to 200L, "silero" to 50L)
        val packageFacts = reqs.associate {
            it.id to WhisperPackageFact(WhisperPackageState.PRESENTE, sizes[it.id] ?: 0L)
        }
        val plan = WhisperRemovalPlanner.plan(
            WhisperLocalModel.BASE, PreviewBlockRoute.WHISPER_CPP, facts(), packageFacts,
        )
        assertTrue(plan.allowed)
        assertEquals(listOf("ggml:base"), plan.removed.map { it.id })
        assertEquals(setOf("native", "silero"), plan.kept.map { it.id }.toSet())
        assertEquals(100L, plan.freedBytes)
        assertTrue(plan.warning.contains("dois microfones"))
        assertEquals("arquivos do modelo removidos", plan.unavailableReason)
    }

    @Test
    fun remocaoDeModeloInteiroRespeitaOutroModeloMotorEPaginaAntiga() {
        val routes = WhisperLocalRoutes.routes.filter {
            WhisperLocalRoutes.routeOffered(WhisperLocalModel.BASE, it)
        }
        val reqs = routes.flatMap { WhisperLocalRoutes.packagesFor(WhisperLocalModel.BASE, it) }
            .associateBy { it.id }.values.toList()
        val sizes = mapOf(
            "ggml:base" to 100L, "native" to 200L, "silero" to 50L, "qairt" to 30L,
            "ort-model:${WhisperLocalModel.BASE.ortModel}" to 40L,
            "npu-model:${WhisperLocalModel.BASE.ortModel}" to 60L,
        )
        val packageFacts = reqs.associate {
            it.id to WhisperPackageFact(WhisperPackageState.PRESENTE, sizes[it.id] ?: 0L)
        }
        // Sem referência externa: os compartilhados entre modelos ficam
        // (native/silero/qairt usados por outros modelos/rotas); o resto sai.
        val aberto = WhisperRemovalPlanner.plan(
            WhisperLocalModel.BASE, null, facts(), packageFacts,
        )
        assertTrue(aberto.allowed)
        assertEquals(
            setOf("native", "silero"),
            aberto.packagesKeepingShared(),
        )
        assertTrue(aberto.removed.any { it.id == "ggml:base" })
        assertTrue(aberto.removed.any { it.id.startsWith("ort-model:") })

        // Página antiga usa o ggml: o arquivo compartilhado fica.
        val antiga = WhisperRemovalPlanner.plan(
            WhisperLocalModel.BASE, null, facts(), packageFacts,
            externalReferences = setOf("ggml:base"),
        )
        assertTrue(antiga.kept.any { it.id == "ggml:base" })
        assertFalse(antiga.removed.any { it.id == "ggml:base" })
        assertEquals(
            aberto.freedBytes - 100L,
            antiga.freedBytes,
        )

        // Modelo em uso: recusa com motivo e não apaga nada.
        val uso = WhisperRemovalPlanner.plan(
            WhisperLocalModel.BASE, null, facts(), packageFacts,
            inUseModels = setOf(WhisperLocalModel.BASE),
        )
        assertFalse(uso.allowed)
        assertTrue(uso.reason.contains("em uso"))
        assertTrue(uso.removed.isEmpty())
        assertEquals(0L, uso.freedBytes)
    }

    private fun WhisperRemovalPlan.packagesKeepingShared(): Set<String> =
        kept.map { it.id }.toSet()

    @Test
    fun removerVersaoOrtNaoDeixaActiveOrfaoERecusaEmUso() {
        val root = temp.newFolder("ort-remove")
        val versions = File(root, "versions").apply { mkdirs() }
        val a = File(versions, "aaaaaaaaaaaaaaaa").apply {
            mkdirs(); File(this, "pacote-validado.json").writeText("{}")
        }
        val b = File(versions, "bbbbbbbbbbbbbbbb").apply {
            mkdirs(); File(this, "pacote-validado.json").writeText("{}")
        }
        val active = File(root, "active")
        active.writeText("aaaaaaaaaaaaaaaa")

        assertTrue(WhisperOrtPackageInstaller.removerVersao(root, "aaaaaaaaaaaaaaaa", emptySet()))
        assertFalse("versão ativa removida some do disco", a.exists())
        assertTrue("a outra versão fica", b.exists())
        assertEquals(
            "active deixa de apontar para a versão apagada",
            "bbbbbbbbbbbbbbbb", active.readText().trim(),
        )

        assertTrue(WhisperOrtPackageInstaller.removerVersao(root, "bbbbbbbbbbbbbbbb", emptySet()))
        assertFalse(b.exists())
        assertFalse("sem outra versão, active não fica órfão", active.exists())

        val c = File(versions, "cccccccccccccccc").apply {
            mkdirs(); File(this, "pacote-validado.json").writeText("{}")
        }
        active.writeText("cccccccccccccccc")
        assertFalse(
            "versão em uso não pode ser removida",
            WhisperOrtPackageInstaller.removerVersao(root, "cccccccccccccccc", setOf("cccccccccccccccc")),
        )
        assertTrue(c.exists())
        assertEquals("cccccccccccccccc", active.readText().trim())
        assertFalse(
            "chave fora do formato/caminho canônico é recusada",
            WhisperOrtPackageInstaller.removerVersao(root, "../fora", emptySet()),
        )
    }

    private fun dataBytes(size: Int): ByteArray =
        ByteArray(size) { i -> ((i * 31 + 7) and 0xFF).toByte() }

    private fun sha(b: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(b).joinToString("") { "%02x".format(it) }

    private fun serverFor(data: ByteArray): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path != "/m.bin") return MockResponse().setResponseCode(404)
                val range = request.getHeader("Range")
                if (range != null && range.matches(Regex("bytes=(\\d+)-"))) {
                    val from = range.substringAfter("bytes=").substringBefore("-").toInt()
                    if (from < data.size) {
                        val slice = data.copyOfRange(from, data.size)
                        return MockResponse().setResponseCode(206)
                            .addHeader("Content-Range", "bytes $from-${data.size - 1}/${data.size}")
                            .addHeader("ETag", "\"v1\"")
                            .setBody(Buffer().write(slice))
                    }
                    return MockResponse().setResponseCode(416)
                }
                return MockResponse().setResponseCode(200)
                    .addHeader("ETag", "\"v1\"")
                    .setBody(Buffer().write(data))
            }
        }
        server.start()
        return server
    }

    @Test
    fun ggmlCancelaRetomaEConfereShaAntesDeAtivar() {
        val data = dataBytes(300_000)
        val server = serverFor(data)
        try {
            val dir = temp.newFolder("ggml")
            val entry = LocalAsrManifest.FileEntry(
                id = "ggml:test", key = "m.bin", role = "model",
                bytes = data.size.toLong(), sha256 = sha(data), abi = null, soc = null,
            )
            val downloader = WhisperGgmlDownload(OkHttpClient(), dir, server.url("/").toString())
            val finalFor = File(dir, "ggml-tiny.bin")
            val part = File(finalFor.path + ".part")
            var cancel = false
            val primeira = downloader.downloadVerified(
                entry, finalFor,
                cancel = { cancel },
                onProgress = { downloaded, _ -> if (downloaded >= 64_000L) cancel = true },
            )
            assertEquals(LocalAsrDownloader.Status.CANCELLED, primeira.status)
            assertFalse("cancelar não ativa arquivo final", finalFor.exists())
            assertTrue("o progresso cancelado é preservado", part.isFile && part.length() > 0L)
            val parcial = part.length()

            // Retomada (nova instância, como app reaberto): continua do .part.
            val retomada = WhisperGgmlDownload(OkHttpClient(), dir, server.url("/").toString())
                .downloadVerified(entry, finalFor, { false }, { _, _ -> })
            assertTrue("retomada conclui", retomada.ok)
            assertEquals(LocalAsrDownloader.Status.COMPLETE, retomada.status)
            assertTrue("arquivo ativo só existe depois de íntegro", finalFor.isFile)
            assertEquals("conteúdo confere com o esperado", sha(data), sha(finalFor.readBytes()))
            assertTrue("a retomada aproveitou o parcial ($parcial bytes)", parcial > 0L)

            // Já íntegro: não volta à rede.
            val antes = server.requestCount
            val denovo = WhisperGgmlDownload(OkHttpClient(), dir, server.url("/").toString())
                .downloadVerified(entry, finalFor, { false }, { _, _ -> })
            assertEquals(LocalAsrDownloader.Status.ALREADY_COMPLETE, denovo.status)
            assertEquals(antes, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun ggmlComShaErradoNaoAtivaEArquivoCorrompidoTemMotivoClaro() {
        val data = dataBytes(80_000)
        val server = serverFor(data)
        try {
            val dir = temp.newFolder("ggml-bad")
            val wrong = "0".repeat(64)
            val entry = LocalAsrManifest.FileEntry(
                id = "ggml:bad", key = "m.bin", role = "model",
                bytes = data.size.toLong(), sha256 = wrong, abi = null, soc = null,
            )
            val finalFor = File(dir, "ggml-tiny.bin")
            val outcome = WhisperGgmlDownload(OkHttpClient(), dir, server.url("/").toString())
                .downloadVerified(entry, finalFor, { false }, { _, _ -> })
            assertFalse(outcome.ok)
            assertFalse("SHA divergente nunca ativa o arquivo final", finalFor.exists())
            val reason = WhisperInstallFailure.downloadReason(outcome.message)
            assertTrue("motivo claro de corrupção: $reason", reason.contains("corrompido", ignoreCase = true))
            assertFalse(
                "arquivo corrompido é descartado para tentar de novo",
                File(finalFor.path + ".part").exists(),
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun faltaDeEspacoERedeTemMotivoClaro() {
        assertNull(WhisperInstallFailure.spaceReason(100L, 100L))
        val space = WhisperInstallFailure.spaceReason(150L, 100L)
        assertNotNull(space)
        assertTrue(space!!.contains("Espaço insuficiente"))
        assertTrue(space.contains("50"))
        val network = WhisperInstallFailure.downloadReason("rede: timeout")
        assertTrue(network.contains("Falha de rede"))
        val retry = WhisperInstallFailure.downloadReason("HTTP 503")
        assertTrue(retry.contains("Tente de novo"))
    }
}
